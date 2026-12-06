package com.wisread.modelregistry;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.service.ConfigAdminService;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.entity.EmbeddingRebuildJob;
import com.wisread.entity.ModelRegistry;
import com.wisread.exception.ApiException;
import com.wisread.repository.EmbeddingRebuildJobRepository;
import com.wisread.repository.ModelRegistryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * A13 Embedding 模型切换服务（需求文档 5.14，SaaS 阶段二）。
 *
 * <p>模型变更规则（文档 5.14）：切换不能简单改配置，必须先完成兼容性校验，
 * 再走影子重建任务：重建期间旧向量（embedding 列）持续可检索，新向量写入影子列
 * （embedding_shadow），全量生成并校验通过后在单事务内完成「切换版本 + 旧向量清理」；
 * 任何一步失败旧版本继续服务、影子向量整体废弃（原子性）。
 *
 * <p>本期交付边界：仅支持同维度模型切换（目标维度必须 = 当前 VECTOR 列维度），
 * 异维度模型在校验阶段直接拒绝（兼容性校验 + 拒绝机制），异维度存储扩展待专项设计；
 * 目标模型还必须是平台白名单（model_registry.enabled）且已接入运行时（DashScope 协议）。
 */
@Service
public class EmbeddingModelAdminService {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingModelAdminService.class);

    /** 当前向量列维度（document_chunks / knowledge_chunks 均 VECTOR(1024)，V1/V10）。 */
    public static final int CURRENT_VECTOR_DIMENSIONS = 1024;

    /** 已接入运行时的模型供应方（DashScope 原生协议，spring-ai-alibaba starter）。 */
    private static final String PROVIDER_RUNTIME = "dashscope";

    private final ModelRegistryRepository modelRegistryRepository;
    private final EmbeddingRebuildJobRepository rebuildJobRepository;
    private final ConfigService configService;
    private final ConfigAdminService configAdminService;
    private final EmbeddingShadowSwitchService shadowSwitchService;
    private final EmbeddingRebuildJobRunner rebuildJobRunner;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final String runtimeEmbeddingModel;

    public EmbeddingModelAdminService(ModelRegistryRepository modelRegistryRepository,
                                      EmbeddingRebuildJobRepository rebuildJobRepository,
                                      ConfigService configService,
                                      ConfigAdminService configAdminService,
                                      EmbeddingShadowSwitchService shadowSwitchService,
                                      EmbeddingRebuildJobRunner rebuildJobRunner,
                                      JdbcTemplate jdbcTemplate,
                                      ObjectMapper objectMapper,
                                      @Value("${spring.ai.dashscope.embedding.options.model:qwen3.7-text-embedding-flash}")
                                      String runtimeEmbeddingModel) {
        this.modelRegistryRepository = modelRegistryRepository;
        this.rebuildJobRepository = rebuildJobRepository;
        this.configService = configService;
        this.configAdminService = configAdminService;
        this.shadowSwitchService = shadowSwitchService;
        this.rebuildJobRunner = rebuildJobRunner;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.runtimeEmbeddingModel = runtimeEmbeddingModel;
    }

    /**
     * 平台 Embedding 模型白名单（model_registry，model_type=EMBEDDING），
     * 附当前租户生效模型、运行时接入标记与预计重建范围，供前端切换页展示。
     */
    public EmbeddingModelList listModels(Long tenantId) {
        List<ModelRegistry> registry = modelRegistryRepository.selectList(
                new LambdaQueryWrapper<ModelRegistry>()
                        .eq(ModelRegistry::getModelType, ModelRegistry.TYPE_EMBEDDING)
                        .orderByAsc(ModelRegistry::getId));
        String currentModel = currentModel(tenantId);
        long projectChunks = countProjectChunks(tenantId, null);
        long kbChunks = countKbChunks(tenantId, null);
        log.info("Embedding 模型白名单查询完成 tenantId={} models={} current={} projectChunks={} kbChunks={}",
                tenantId, registry.size(), currentModel, projectChunks, kbChunks);
        return new EmbeddingModelList(
                registry.stream()
                        .map(row -> new EmbeddingModelInfo(
                                row.getId(),
                                row.getProvider(),
                                row.getModelName(),
                                row.getDimensions(),
                                Boolean.TRUE.equals(row.getEnabled()),
                                PROVIDER_RUNTIME.equals(row.getProvider()),
                                row.getModelName().equals(currentModel)))
                        .toList(),
                currentModel,
                runtimeEmbeddingModel,
                CURRENT_VECTOR_DIMENSIONS,
                new RebuildScope(projectChunks, kbChunks));
    }

    /**
     * 发起模型切换（仅 Workspace OWNER，Controller 侧把关）：
     * 兼容性校验 → 写 A13 租户配置 → 创建影子重建任务 → 异步执行。
     * 校验失败抛结构化 4xx；任务创建后立即返回任务快照（进度经 status 接口轮询）。
     */
    public EmbeddingRebuildJob switchModel(Long tenantId, Long workspaceId, Long userId,
                                           String targetModel, String reason) {
        ModelRegistry target = validateTarget(tenantId, targetModel);
        String currentModel = currentModel(tenantId);

        // 写 A13 租户配置（新上传文档即刻使用新模型；存量向量由重建任务对齐）
        ObjectNode a13Value = objectMapper.createObjectNode();
        a13Value.put("model", target.getModelName());
        a13Value.put("dimensions", target.getDimensions());
        configAdminService.updateTenantConfig(tenantId, ConfigKeyRegistry.A13_EMBEDDING_MODEL.configKey(),
                a13Value, userId, reason != null ? reason : "A13 Embedding 模型切换（影子重建）");

        EmbeddingRebuildJob job = new EmbeddingRebuildJob();
        job.setTenantId(tenantId);
        job.setTriggeredBy(userId);
        job.setOldModel(currentModel);
        job.setTargetModel(target.getModelName());
        job.setTargetDimensions(target.getDimensions());
        job.setStatus(EmbeddingRebuildJob.STATUS_PENDING);
        job.setScopeProjectChunks(countProjectChunks(tenantId, target.getModelName()));
        job.setScopeKbChunks(countKbChunks(tenantId, target.getModelName()));
        job.setRebuiltProjectChunks(0L);
        job.setRebuiltKbChunks(0L);
        rebuildJobRepository.insert(job);
        log.info("A13 影子重建任务已创建 jobId={} tenantId={} workspaceId={} userId={} oldModel={} targetModel={} scope(project/kb)={}/{}",
                job.getId(), tenantId, workspaceId, userId, currentModel, target.getModelName(),
                job.getScopeProjectChunks(), job.getScopeKbChunks());

        rebuildJobRunner.runJob(job.getId());
        return job;
    }

    /** 查询租户最近一次重建任务（无则 null）。 */
    public EmbeddingRebuildJob getLatestJob(Long tenantId) {
        List<EmbeddingRebuildJob> jobs = rebuildJobRepository.findByTenantId(tenantId);
        return jobs.isEmpty() ? null : jobs.get(0);
    }

    /**
     * 取消重建任务：仅 PENDING / RUNNING 可取消（SWITCHING 为单事务切换中不可中断）。
     * 取消后影子向量整体废弃（旧版本继续服务），任务标记 CANCELLED。
     */
    public EmbeddingRebuildJob cancel(Long tenantId, Long userId) {
        EmbeddingRebuildJob job = rebuildJobRepository.findActiveByTenantId(tenantId);
        if (job == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
        }
        if (EmbeddingRebuildJob.STATUS_SWITCHING.equals(job.getStatus())) {
            log.info("A13 重建任务取消被拒：原子切换进行中 jobId={} tenantId={} userId={}", job.getId(), tenantId, userId);
            throw new ApiException(HttpStatus.CONFLICT, "rebuild switching in progress, cannot cancel");
        }
        job.setStatus(EmbeddingRebuildJob.STATUS_CANCELLED);
        job.setErrorMessage("用户取消");
        job.setCompletedAt(Instant.now());
        rebuildJobRepository.updateById(job);
        shadowSwitchService.clearShadow(tenantId);
        log.warn("A13 影子重建任务已取消（影子向量废弃，旧版本继续服务） jobId={} tenantId={} userId={}",
                job.getId(), tenantId, userId);
        return job;
    }

    /**
     * 兼容性校验（文档 5.14 模型变更规则 1~5）：
     * <ol>
     *   <li>模型在平台白名单（model_registry，EMBEDDING + enabled）；</li>
     *   <li>维度与当前向量列兼容（异维度直接拒绝）；</li>
     *   <li>已接入运行时（DashScope 协议）；</li>
     *   <li>无进行中的重建任务（409）；</li>
     *   <li>目标模型与当前生效模型一致且无存量旧版本向量时拒绝（无需切换）。</li>
     * </ol>
     */
    private ModelRegistry validateTarget(Long tenantId, String targetModel) {
        if (targetModel == null || targetModel.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "目标模型不能为空");
        }
        ModelRegistry target = modelRegistryRepository.selectOne(
                new LambdaQueryWrapper<ModelRegistry>()
                        .eq(ModelRegistry::getModelType, ModelRegistry.TYPE_EMBEDDING)
                        .eq(ModelRegistry::getModelName, targetModel));
        if (target == null) {
            log.info("A13 切换被拒：模型不在平台白名单 tenantId={} target={}", tenantId, targetModel);
            throw new ApiException(HttpStatus.BAD_REQUEST, "目标模型不在平台白名单");
        }
        if (!Boolean.TRUE.equals(target.getEnabled())) {
            log.info("A13 切换被拒：模型已被平台禁用 tenantId={} target={}", tenantId, targetModel);
            throw new ApiException(HttpStatus.BAD_REQUEST, "目标模型已被平台禁用");
        }
        if (target.getDimensions() == null || target.getDimensions() != CURRENT_VECTOR_DIMENSIONS) {
            log.info("A13 切换被拒：向量维度不兼容（异维度暂不支持） tenantId={} target={} dimensions={}",
                    tenantId, targetModel, target.getDimensions());
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "向量维度不兼容：目标模型 " + target.getDimensions() + " 维 ≠ 当前 " + CURRENT_VECTOR_DIMENSIONS
                            + " 维，异维度模型暂不支持切换");
        }
        if (!PROVIDER_RUNTIME.equals(target.getProvider())) {
            log.info("A13 切换被拒：模型供应方未接入运行时 tenantId={} target={} provider={}",
                    tenantId, targetModel, target.getProvider());
            throw new ApiException(HttpStatus.BAD_REQUEST, "目标模型供应方未接入运行时，暂不支持切换");
        }
        EmbeddingRebuildJob active = rebuildJobRepository.findActiveByTenantId(tenantId);
        if (active != null) {
            log.info("A13 切换被拒：已有进行中的重建任务 jobId={} tenantId={} target={}",
                    active.getId(), tenantId, targetModel);
            throw new ApiException(HttpStatus.CONFLICT,
                    "已有进行中的重建任务（jobId=" + active.getId() + "），请等待完成或取消后再切换");
        }
        String currentModel = currentModel(tenantId);
        long stale = countProjectChunks(tenantId, targetModel) + countKbChunks(tenantId, targetModel);
        if (targetModel.equals(currentModel) && stale == 0) {
            log.info("A13 切换被拒：目标模型与当前生效模型一致且无旧版本向量 tenantId={} target={}", tenantId, targetModel);
            throw new ApiException(HttpStatus.BAD_REQUEST, "目标模型与当前生效模型一致，无需切换");
        }
        return target;
    }

    /** 当前租户 A13 生效模型（分层合并 + 内置兜底）。 */
    public String currentModel(Long tenantId) {
        JsonNode a13 = configService.getJson(tenantId, ConfigKeyRegistry.A13_EMBEDDING_MODEL.configKey());
        return a13 != null && a13.hasNonNull("model") ? a13.get("model").asText() : runtimeEmbeddingModel;
    }

    /**
     * 项目链（document_chunks）待重建分块数。
     * {@code excludeModel} 非空时排除已是目标模型版本的分块（新上传文档无需重建）。
     */
    private long countProjectChunks(Long tenantId, String excludeModel) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM document_chunks WHERE tenant_id = ? "
                        + "AND (embedding_model_version IS NULL OR embedding_model_version <> ?)",
                Long.class, tenantId, excludeModel == null ? "" : excludeModel);
        return count == null ? 0 : count;
    }

    /** 知识库链（knowledge_chunks）待重建分块数，口径同 {@link #countProjectChunks}。 */
    private long countKbChunks(Long tenantId, String excludeModel) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM knowledge_chunks WHERE tenant_id = ? "
                        + "AND (embedding_model_version IS NULL OR embedding_model_version <> ?)",
                Long.class, tenantId, excludeModel == null ? "" : excludeModel);
        return count == null ? 0 : count;
    }

    // ---- 响应载体（record，Controller 直接序列化） ----

    /** 单个白名单模型信息。 */
    public record EmbeddingModelInfo(Long id, String provider, String modelName, Integer dimensions,
                                     boolean enabled, boolean runtimeAvailable, boolean current) {
    }

    /** 预计重建范围。 */
    public record RebuildScope(long projectChunks, long kbChunks) {
    }

    /** 白名单列表 + 当前生效模型 + 运行时模型 + 预计重建范围。 */
    public record EmbeddingModelList(List<EmbeddingModelInfo> models, String currentModel,
                                     String runtimeModel, int currentDimensions, RebuildScope rebuildScope) {
    }
}
