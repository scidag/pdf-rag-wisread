package com.wisread.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.entity.KnowledgeDocument;
import com.wisread.exception.ApiException;
import com.wisread.model.ChunkingParams;
import com.wisread.model.DocumentParsingResult;
import com.wisread.model.EmbeddingAttribution;
import com.wisread.model.PageText;
import com.wisread.model.TextChunk;
import com.wisread.repository.KnowledgeDocumentRepository;
import com.wisread.service.ChunkingService;
import com.wisread.service.DocumentParsingService;
import com.wisread.service.EmbeddingService;
import com.wisread.service.KnowledgeBaseService;
import com.wisread.service.KnowledgeDocumentProcessingService;
import com.wisread.service.KnowledgeVectorIndexingService;
import com.wisread.service.MinioStorageService;
import com.wisread.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 知识库文档处理异步流水线实现。
 *
 * <p>行为对齐现有 {@code DocumentProcessingServiceImpl}（失败自动重试 1 次、
 * 定时恢复卡死任务），但操作的是知识库专属表（knowledge_documents / knowledge_chunks），
 * 状态机统一为 UPLOADED → PROCESSING → INDEXED / FAILED，且每次状态变化都调用
 * {@link KnowledgeBaseService#refreshDerivedStatus} 派生知识库整体状态。
 *
 * <p>实现要点（@Async 后台执行，端到端数据流）：
 * <ol>
 *   <li>CAS 抢占：仅当文档仍为 UPLOADED 时原子置为 PROCESSING，避免并发重复处理。</li>
 *   <li>从 MinIO 取回文件字节，按文档类型抽取文本（DocumentParsingService）。</li>
 *   <li>逐页分块（ChunkingService），累加 token 数并做全局上限校验（50 万，超出 422 失败）。</li>
 *   <li>对全部文本做 embedding，调用 KnowledgeVectorIndexingService 写入 knowledge_chunks。</li>
 *   <li>成功后状态推进到 INDEXED，回写页数、token 数、embedding 模型版本。</li>
 * </ol>
 *
 * <p>失败重试：首次失败（retryCount &lt; 1）清理已写向量、回退 UPLOADED 并立即重试一次；
 * 仍失败则置为 FAILED 并保留错误信息。无文本/扫描件文档直接以 422 失败。
 */
@Service
public class KnowledgeDocumentProcessingServiceImpl implements KnowledgeDocumentProcessingService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeDocumentProcessingServiceImpl.class);

    // 单文档 token 总量上限（A3 配置缺失时的内置兜底，超出视为不合规文档，直接失败）
    private static final int FALLBACK_MAX_TOKEN_COUNT = 500_000;
    // 自动重试次数兜底（A4 配置缺失时；0 表示不自动重试，需求文档 5.5）
    private static final int FALLBACK_RETRY_LIMIT = 2;

    private final KnowledgeDocumentRepository knowledgeDocumentRepository;
    private final KnowledgeVectorIndexingService knowledgeVectorIndexingService;
    private final DocumentParsingService documentParsingService;
    private final ChunkingService chunkingService;
    private final EmbeddingService embeddingService;
    private final MinioStorageService minioStorageService;
    private final KnowledgeBaseService knowledgeBaseService;
    private final ConfigService configService;
    private final String embeddingModelVersion;

    // 卡死任务判定阈值：PROCESSING 状态停留超过该时长视为执行超时
    @Value("${wisread.document.run-timeout-ms:600000}")
    private long runTimeoutMs;

    // UPLOADED 停留阈值：超过该时长仍未被异步任务抢占，视为触发丢失（竞态/重启/拒绝），由恢复任务重新投递
    private static final Duration UPLOADED_STUCK_THRESHOLD = Duration.ofMinutes(2);

    public KnowledgeDocumentProcessingServiceImpl(
            KnowledgeDocumentRepository knowledgeDocumentRepository,
            KnowledgeVectorIndexingService knowledgeVectorIndexingService,
            DocumentParsingService documentParsingService,
            ChunkingService chunkingService,
            EmbeddingService embeddingService,
            MinioStorageService minioStorageService,
            KnowledgeBaseService knowledgeBaseService,
            ConfigService configService,
            @Value("${spring.ai.dashscope.embedding.options.model:qwen3.7-text-embedding-flash}") String embeddingModelVersion
    ) {
        this.knowledgeDocumentRepository = knowledgeDocumentRepository;
        this.knowledgeVectorIndexingService = knowledgeVectorIndexingService;
        this.documentParsingService = documentParsingService;
        this.chunkingService = chunkingService;
        this.embeddingService = embeddingService;
        this.minioStorageService = minioStorageService;
        this.knowledgeBaseService = knowledgeBaseService;
        this.configService = configService;
        this.embeddingModelVersion = embeddingModelVersion;
    }

    /**
     * 异步处理知识库文档入口。
     *
     * <p>标注 {@code @Async("documentTaskExecutor")}，调用方（上传/重新解析接口）不会阻塞，
     * 真正的流水线在 {@code documentTaskExecutor} 线程池中执行。
     */
    @Override
    @Async("documentTaskExecutor")
    public void processDocument(Long documentId, Long userId) {
        processInternal(documentId, userId);
    }

    /**
     * 处理流水线核心。
     *
     * <p>依次完成：CAS 抢占 UPLOADED→PROCESSING → MinIO 取文件 → 解析定位片段 →
     * 分块并累计 token → token 上限校验 → 批量 embedding → 写入 knowledge_chunks →
     * 状态推进到 INDEXED；每个状态变化点都刷新知识库派生状态。
     */
    private void processInternal(Long documentId, Long userId) {
        long startNanos = System.nanoTime();
        // 异步线程中文档可能已被并发删除，查不到时直接放弃本次处理
        KnowledgeDocument document = knowledgeDocumentRepository.findById(documentId).orElse(null);
        if (document == null) {
            log.debug("知识库文档处理放弃：文档不存在（可能已被删除） documentId={} userId={}", documentId, userId);
            return;
        }
        // 原子抢占 UPLOADED -> PROCESSING，避免并发重复处理；抢占失败说明他人已接管
        if (knowledgeDocumentRepository.claimProcessing(documentId) == 0) {
            log.info("知识库文档处理跳过：已被其他线程抢占 documentId={}", documentId);
            return;
        }
        log.info("知识库文档处理开始 documentId={} knowledgeBaseId={} userId={} workspaceId={} filename={} attempt={}",
                documentId, document.getKnowledgeBaseId(), userId, document.getWorkspaceId(),
                document.getFilename(), document.getRetryCount());
        document.setStatus(KnowledgeDocument.STATUS_PROCESSING);
        document.setErrorMessage(null);
        knowledgeDocumentRepository.updateById(document);
        knowledgeBaseService.refreshDerivedStatus(document.getKnowledgeBaseId());

        try {
            // 幂等：重新处理前清理旧向量，避免部分失败后残留脏数据
            knowledgeVectorIndexingService.deleteByDocumentId(documentId);
            // 从对象存储取回原始字节
            byte[] fileBytes = minioStorageService.getObject(document.getFileKey());
            log.debug("知识库文档 MinIO 取件完成 documentId={} bytes={}", documentId, fileBytes.length);
            // A5 分块与解析参数：资源级 KB 覆盖 → 租户级 → 平台默认（异步链路从父文档行取租户值）
            ChunkingParams chunkingParams = resolveChunkingParams(
                    document.getTenantId(), document.getWorkspaceId(), document.getKnowledgeBaseId(), null);
            // 按文档类型抽取定位片段
            DocumentParsingResult parsingResult = documentParsingService.parse(fileBytes, document.getFileType(), chunkingParams);
            List<PageText> pages = parsingResult.segments();
            log.info("知识库文档解析完成 documentId={} locations={}", documentId, parsingResult.locationCount());
            // 所有定位片段均为空文本，视为扫描件/空文档，直接失败
            if (pages.stream().allMatch(page -> page.text().isBlank())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "文档为扫描件或无文本内容，无法解析");
            }

            // 逐页分块，使用 nextChunkIndex 维持全局块序号连续
            List<TextChunk> chunks = new ArrayList<>();
            int nextChunkIndex = 0;
            int totalTokens = 0;
            for (PageText page : pages) {
                List<TextChunk> pageChunks = chunkingService.splitPage(page, nextChunkIndex, chunkingParams);
                chunks.addAll(pageChunks);
                nextChunkIndex += pageChunks.size();
                totalTokens += pageChunks.stream().mapToInt(TextChunk::tokenCount).sum();
            }
            log.info("知识库文档分块完成 documentId={} chunks={} totalTokens={}", documentId, chunks.size(), totalTokens);
            // A3 单文档 token 上限（解析分块后才能得出精确值，需求文档 5.4 / 10.4）：
            // 超限任务直接置 FAILED（不重试、不进入 embedding，因而不产生配额扣减）
            Long a3Limit = configService.getLong(document.getTenantId(), document.getWorkspaceId(), null, null,
                    ConfigKeyRegistry.A3_DOCUMENT_TOKEN_LIMIT.configKey());
            int maxTokenCount = a3Limit != null ? a3Limit.intValue() : FALLBACK_MAX_TOKEN_COUNT;
            if (totalTokens > maxTokenCount) {
                failOnTokenLimit(document, totalTokens, maxTokenCount);
                return;
            }

            // 批量向量化并写入 knowledge_chunks
            // 用量归属从文档行显式传入（异步/系统路径可能无请求上下文），避免 TenantContext 缺失时归属留空
            List<String> texts = chunks.stream().map(TextChunk::content).toList();
            List<float[]> embeddings = embeddingService.embed(texts, userId, new EmbeddingAttribution(
                    document.getTenantId(), document.getWorkspaceId(), document.getKnowledgeBaseId(), null));
            // 租户字段从已加载的文档行取值（而非 TenantContext）：
            // 定时卡死恢复等系统路径没有请求上下文，从父实体行取值更稳妥
            knowledgeVectorIndexingService.saveChunks(
                    document.getKnowledgeBaseId(), documentId, userId,
                    document.getTenantId(), document.getWorkspaceId(),
                    chunks, embeddings, embeddingModelVersion);

            // 处理成功：回写元信息并推进状态机到 INDEXED
            document.setPageCount(parsingResult.locationCount());
            document.setTokenCount(totalTokens);
            document.setEmbeddingModelVersion(embeddingModelVersion);
            document.setStatus(KnowledgeDocument.STATUS_INDEXED);
            document.setErrorMessage(null);
            knowledgeDocumentRepository.updateById(document);
            knowledgeBaseService.refreshDerivedStatus(document.getKnowledgeBaseId());
            log.info("知识库文档索引成功 documentId={} knowledgeBaseId={} status=UPLOADED→INDEXED chunks={} tokens={} pages={} costMs={}",
                    documentId, document.getKnowledgeBaseId(), chunks.size(), totalTokens,
                    parsingResult.locationCount(), (System.nanoTime() - startNanos) / 1_000_000);
        } catch (Exception exception) {
            // 统一进入失败处理（含重试逻辑）
            log.error("知识库文档处理异常 documentId={} filename={} attempt={} costMs={}",
                    documentId, document.getFilename(), document.getRetryCount(),
                    (System.nanoTime() - startNanos) / 1_000_000, exception);
            handleFailure(document, exception);
        }
    }

    /**
     * A3 超限终局：任务直接置 FAILED（跳过自动重试——超限属不可恢复错误，需求文档 5.4/5.5），
     * 不进入 embedding 因而不产生配额扣减。
     */
    private void failOnTokenLimit(KnowledgeDocument document, int totalTokens, int maxTokenCount) {
        String message = "文档 token 数 " + totalTokens + " 超过上限 " + maxTokenCount + "，无法索引";
        log.warn("知识库文档 token 超过 A3 上限，任务置 FAILED（不重试、不产生配额扣减） documentId={} knowledgeBaseId={} totalTokens={} limit={}",
                document.getId(), document.getKnowledgeBaseId(), totalTokens, maxTokenCount);
        document.setStatus(KnowledgeDocument.STATUS_FAILED);
        document.setErrorMessage(message);
        knowledgeDocumentRepository.updateById(document);
        knowledgeBaseService.refreshDerivedStatus(document.getKnowledgeBaseId());
    }

    /**
     * 解析 A5 分块与解析参数（a5_chunking_params，Tenant/KB/Project 层级）。
     * 异步链路从父文档行取租户/空间值；KB 链带 resourceType=KB。
     */
    private ChunkingParams resolveChunkingParams(Long tenantId, Long workspaceId, Long kbId, Long projectId) {
        String resourceType = kbId != null ? ConfigScope.RESOURCE_TYPE_KB
                : (projectId != null ? ConfigScope.RESOURCE_TYPE_PROJECT : null);
        Long resourceId = kbId != null ? kbId : projectId;
        JsonNode node = configService.getJson(tenantId, workspaceId, resourceType, resourceId,
                ConfigKeyRegistry.A5_CHUNKING_PARAMS.configKey());
        if (node == null || !node.isObject()) {
            return ChunkingParams.defaults();
        }
        return ChunkingParams.of(
                node.path("minChars").asInt(300),
                node.path("maxChars").asInt(512),
                node.path("overlap").asInt(80),
                node.path("targetTokens").asInt(350),
                node.path("maxUnits").asInt(120));
    }

    /**
     * A4 自动重试次数上限（a4_auto_retry_limit，租户级）：从文档行取租户值读配置，
     * 0 表示不自动重试；无租户值（理论不发生，内置兜底存在）回退默认 2。
     */
    private int resolveRetryLimit(Long tenantId) {
        Long limit = configService.getLong(tenantId, ConfigKeyRegistry.A4_AUTO_RETRY_LIMIT.configKey());
        return limit == null ? FALLBACK_RETRY_LIMIT : Math.max(0, limit.intValue());
    }

    /**
     * 失败处理与重试。
     *
     * <p>为什么：首次失败（retryCount 未达 A4 上限）先清理可能已写入的向量，回退状态到
     * UPLOADED 再立即重试，提升偶发错误（如模型超时）的成功率；
     * 达到上限则置为 FAILED 并保留错误信息供前端展示。
     * 每次状态变化都刷新知识库派生状态。
     */
    private void handleFailure(KnowledgeDocument document, Exception exception) {
        int retryLimit = resolveRetryLimit(document.getTenantId());
        if (document.getRetryCount() < retryLimit) {
            // 清理本次可能已写入的部分向量，避免脏数据
            knowledgeVectorIndexingService.deleteByDocumentId(document.getId());
            document.setRetryCount(document.getRetryCount() + 1);
            // 回退状态，等待立即重试
            document.setStatus(KnowledgeDocument.STATUS_UPLOADED);
            document.setErrorMessage(exception.getMessage());
            knowledgeDocumentRepository.updateById(document);
            knowledgeBaseService.refreshDerivedStatus(document.getKnowledgeBaseId());
            log.warn("知识库文档处理失败，自动重试 documentId={} retryCount={} retryLimit={} status=PROCESSING→UPLOADED reason={}",
                    document.getId(), document.getRetryCount(), retryLimit, exception.getMessage());
            // 立即重试一次
            processInternal(document.getId(), document.getUserId());
        } else {
            // 已达重试上限，标记为最终失败
            document.setStatus(KnowledgeDocument.STATUS_FAILED);
            document.setErrorMessage(exception.getMessage());
            knowledgeDocumentRepository.updateById(document);
            knowledgeBaseService.refreshDerivedStatus(document.getKnowledgeBaseId());
            log.error("知识库文档索引最终失败 documentId={} knowledgeBaseId={} status=→FAILED reason={}",
                    document.getId(), document.getKnowledgeBaseId(), exception.getMessage());
        }
    }

    /**
     * 定时恢复卡死任务：回收 PROCESSING 状态停留超过 run-timeout-ms 的知识库文档。
     * 行为对齐现有 recoverStuckJobs：
     *  - 已达重试上限（retryCount &gt;= 1）的卡死文档直接置为 FAILED；
     *  - 未达上限的先消耗一次重试机会（retryCount+1）、复位为 UPLOADED 后立即重新处理。
     * 租户隔离（SaaS 阶段一）：定时线程无请求上下文，涉及 knowledge_documents 等
     * 租户表的 SQL 必须用 {@link TenantContext#runIgnored} 包裹跳过租户注入
     * （操作均按文档主键定位，不涉及跨租户查询）；log.warn 标注系统路径。
     */
    @Override
    @Scheduled(fixedDelayString = "${wisread.document.recovery-interval-ms:30000}")
    public void recoverStuckJobs() {
        log.warn("知识库卡死恢复定时任务执行（系统路径：runIgnored 跳过租户注入）");
        TenantContext.runIgnored(this::recoverStuckJobsInternal);
    }

    private void recoverStuckJobsInternal() {
        Instant threshold = Instant.now().minus(Duration.ofMillis(runTimeoutMs));
        for (KnowledgeDocument document : knowledgeDocumentRepository
                .findByStatusAndUpdatedAtBefore(KnowledgeDocument.STATUS_PROCESSING, threshold)) {
            // A4：已达自动重试上限（retryCount >= a4_auto_retry_limit）的卡死文档直接置为 FAILED
            if (document.getRetryCount() != null && document.getRetryCount() >= resolveRetryLimit(document.getTenantId())) {
                // 已重试过仍卡死，标记为最终失败
                document.setStatus(KnowledgeDocument.STATUS_FAILED);
                document.setErrorMessage("文档处理超时，已达到最大重试次数");
                knowledgeDocumentRepository.updateById(document);
                knowledgeBaseService.refreshDerivedStatus(document.getKnowledgeBaseId());
                log.warn("知识库文档卡死恢复：已达重试上限，标记失败 documentId={} status=PROCESSING→FAILED",
                        document.getId());
                continue;
            }
            // 消耗一次重试机会并复位为 UPLOADED（CAS 抢占要求 UPLOADED 起点），随后立即重新处理
            document.setRetryCount((document.getRetryCount() == null ? 0 : document.getRetryCount()) + 1);
            document.setStatus(KnowledgeDocument.STATUS_UPLOADED);
            document.setErrorMessage("文档处理超时，自动重试");
            knowledgeDocumentRepository.updateById(document);
            knowledgeBaseService.refreshDerivedStatus(document.getKnowledgeBaseId());
            log.warn("知识库文档卡死恢复：超时自动重试 documentId={} status=PROCESSING→UPLOADED",
                    document.getId());
            processInternal(document.getId(), document.getUserId());
        }

        // 兜底：回收"已上传"超过阈值仍未被处理的文档（异步触发丢失场景：
        // 事务提交前竞态、应用重启、线程池拒绝），重新投递；CAS 抢占保证并发安全
        List<KnowledgeDocument> stuckUploaded = knowledgeDocumentRepository.findByStatusAndUpdatedAtBefore(
                KnowledgeDocument.STATUS_UPLOADED, Instant.now().minus(UPLOADED_STUCK_THRESHOLD));
        for (KnowledgeDocument document : stuckUploaded) {
            log.warn("知识库文档卡死恢复：UPLOADED 超时未被处理，重新投递 documentId={} userId={}",
                    document.getId(), document.getUserId());
            processInternal(document.getId(), document.getUserId());
        }
    }
}
