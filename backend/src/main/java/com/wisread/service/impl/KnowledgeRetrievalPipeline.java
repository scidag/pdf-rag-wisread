package com.wisread.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.entity.KnowledgeBase;
import com.wisread.model.ChunkSearchResult;
import com.wisread.model.KnowledgeChunkSearchResult;
import com.wisread.tenant.TenantContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 知识库检索口径的唯一定义点（Chat 绑库问答与 RAG 检索测试端点共用）。
 *
 * <p>为什么抽成静态工具：绑库问答（ChatServiceImpl）与检索测试（KnowledgeRetrievalTestServiceImpl）
 * 必须使用完全一致的"topK 解析 → 阈值过滤 → rerankK 截断"口径，
 * 集中在此处可保证两处行为永不漂移；改动口径只改这一个文件。
 *
 * <p>口径约定（与 ChatServiceImpl 绑库分支一致）：
 * <ul>
 *   <li>topK：SaaS 阶段二 A6（a6_retrieval_top_k，TENANT/KB/PROJECT）优先，读取失败或无值时
 *       回退知识库配置，再回退调用方默认值；</li>
 *   <li>阈值过滤：SaaS 阶段二 A7（a7_similarity_threshold）优先，回退知识库配置；
 *       余弦距离 = 1 - 余弦相似度，distance &gt; 1 - similarityThreshold 丢弃，
 *       阈值未配置（null）时不过滤；</li>
 *   <li>rerank 截断：SaaS 阶段二 A8（a8_rerank_params，enabled/topN）优先，回退知识库配置；
 *       enabled 为 true 且 topN 小于命中数时截前 topN 条，当前 rerank 为占位实现，不重排仅截断。</li>
 * </ul>
 *
 * <p>配置读取失败（Redis/DB 异常）不中断检索：{@link #loadParams} 捕获后 WARN 并回退
 * 知识库配置 / 内置默认值（ConfigService 自带平台 default_value → 注册表内置兜底链路）。
 */
public final class KnowledgeRetrievalPipeline {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeRetrievalPipeline.class);

    private KnowledgeRetrievalPipeline() {
    }

    /**
     * 单次检索的生效口径参数（A6/A7/A8 配置中心生效值 + 库级配置兜底后的最终结果）。
     *
     * @param topK               本次召回上限（A6 生效值）
     * @param similarityThreshold 相似度阈值（A7 生效值，越大越严格；null = 不过滤）
     * @param rerankEnabled      rerank 开关（A8 生效值）
     * @param rerankTopN         rerank 截断数（A8 生效值）
     */
    public record RetrievalParams(int topK, Double similarityThreshold, Boolean rerankEnabled, Integer rerankTopN) {

        /**
         * 单轮口径上限 K（原 KnowledgeRetrievalGrader.resolveSingleRoundCap 口径）：
         * rerank 启用且 topN 已配置时 K = topN（每轮已截断到 topN）；否则 K = topK（召回上限）。
         */
        public int singleRoundCap() {
            return Boolean.TRUE.equals(rerankEnabled) && rerankTopN != null ? rerankTopN : topK;
        }
    }

    /**
     * 解析本次检索实际使用的 topK：知识库已配置用配置值，否则回退默认值。
     */
    public static int resolveTopK(KnowledgeBase knowledgeBase, int fallbackTopK) {
        Integer topK = knowledgeBase.getTopK();
        return topK != null ? topK : fallbackTopK;
    }

    /**
     * 加载知识库链一次检索的生效口径（SaaS 阶段二 A6/A7/A8 接线，唯一定义点）：
     * 配置中心（TENANT/KB 层级，KB 级资源覆盖带 kbId）优先，读取失败或字段缺失回退
     * 知识库表配置，最终回退调用方默认值。租户/空间取自 {@link TenantContext}，
     * 上下文缺失时仅走平台级 + 内置兜底（与租户 pre-filter 的降级语义一致）。
     */
    public static RetrievalParams loadParams(ConfigService configService, KnowledgeBase knowledgeBase, int fallbackTopK) {
        TenantContext.WorkspaceContext context = TenantContext.get();
        Long tenantId = context == null ? null : context.tenantId();
        Long workspaceId = context == null ? null : context.workspaceId();
        String resourceType = ConfigScope.RESOURCE_TYPE_KB;
        Long resourceId = knowledgeBase.getId();

        // A6 检索 topK：配置中心优先，回退库配置，再回退调用方默认值
        Long configTopK = readLongQuietly(configService, tenantId, workspaceId, resourceType, resourceId,
                ConfigKeyRegistry.A6_RETRIEVAL_TOP_K.configKey());
        int topK = configTopK != null
                ? configTopK.intValue()
                : KnowledgeRetrievalPipeline.resolveTopK(knowledgeBase, fallbackTopK);

        // A7 相似度阈值：配置中心优先，回退库配置（null = 不过滤）
        Double configThreshold = readDoubleQuietly(configService, tenantId, workspaceId, resourceType, resourceId,
                ConfigKeyRegistry.A7_SIMILARITY_THRESHOLD.configKey());
        Double threshold = configThreshold != null ? configThreshold : knowledgeBase.getSimilarityThreshold();

        // A8 Rerank 开关与截断数：配置中心优先，回退库配置
        JsonNode rerankParams = readJsonQuietly(configService, tenantId, workspaceId, resourceType, resourceId,
                ConfigKeyRegistry.A8_RERANK_PARAMS.configKey());
        Boolean rerankEnabled = rerankParams != null && rerankParams.hasNonNull("enabled")
                ? rerankParams.get("enabled").asBoolean()
                : knowledgeBase.getRerankEnabled();
        // A8 Rerank 开关与截断数：配置中心优先，回退库配置（库列可空，避免三元拆箱 NPE）
        Integer rerankTopN;
        if (rerankParams != null && rerankParams.hasNonNull("topN") && rerankParams.get("topN").isNumber()) {
            rerankTopN = rerankParams.get("topN").asInt();
        } else {
            rerankTopN = knowledgeBase.getRerankK();
        }

        log.debug("检索口径已解析 knowledgeBaseId={} topK={} threshold={} rerankEnabled={} rerankTopN={} configCenterHit(topK={},threshold={},rerank={})",
                knowledgeBase.getId(), topK, threshold, rerankEnabled, rerankTopN,
                configTopK != null, configThreshold != null, rerankParams != null);
        return new RetrievalParams(topK, threshold, rerankEnabled, rerankTopN);
    }

    /**
     * 对向量检索命中做阈值过滤与 rerankK 截断（顺序保持距离升序不变）。
     * 该方法是 Chat 问答与检索测试共用的唯一过滤口径；阈值与 rerank 参数由
     * {@link #loadParams} 解析（A6/A7/A8 配置中心生效值）传入，编排器为唯一调用方。
     */
    public static List<ChunkSearchResult> filterAndTruncate(
            List<KnowledgeChunkSearchResult> hits,
            KnowledgeBase knowledgeBase,
            RetrievalParams params
    ) {
        Double threshold = params.similarityThreshold();
        List<ChunkSearchResult> filtered = new ArrayList<>(hits.size());
        for (KnowledgeChunkSearchResult hit : hits) {
            if (threshold == null || hit.distance() <= 1 - threshold) {
                filtered.add(new ChunkSearchResult(
                        hit.chunkId(),
                        hit.documentId(),
                        hit.filename(),
                        hit.content(),
                        hit.pageStart(),
                        hit.pageEnd(),
                        hit.locationLabel(),
                        hit.distance()
                ));
            }
        }
        // 记录阈值过滤口径：过滤前后条数，便于观测阈值配置是否过严导致全部命中被丢弃
        log.info("检索阈值过滤 knowledgeBaseId={} threshold={} before={} after={}",
                knowledgeBase.getId(), threshold, hits.size(), filtered.size());
        if (Boolean.TRUE.equals(params.rerankEnabled())) {
            Integer rerankK = params.rerankTopN();
            if (rerankK != null && rerankK < filtered.size()) {
                log.info("rerank 截断 knowledgeBaseId={} rerankK={} before={} after={}",
                        knowledgeBase.getId(), rerankK, filtered.size(), rerankK);
                return filtered.subList(0, rerankK);
            }
        }
        return filtered;
    }

    /** 配置中心单键 LONG 读取；失败不中断检索，WARN 后返回 null（调用方回退内置默认）。 */
    private static Long readLongQuietly(ConfigService configService, Long tenantId, Long workspaceId,
                                        String resourceType, Long resourceId, String configKey) {
        try {
            return configService.getLong(tenantId, workspaceId, resourceType, resourceId, configKey);
        } catch (Exception e) {
            log.warn("配置中心读取失败，回退兜底默认值 configKey={} knowledgeBaseId={}", configKey, resourceId, e);
            return null;
        }
    }

    /** 配置中心单键 DOUBLE 读取；失败不中断检索，WARN 后返回 null。 */
    private static Double readDoubleQuietly(ConfigService configService, Long tenantId, Long workspaceId,
                                            String resourceType, Long resourceId, String configKey) {
        try {
            return configService.getDouble(tenantId, workspaceId, resourceType, resourceId, configKey);
        } catch (Exception e) {
            log.warn("配置中心读取失败，回退兜底默认值 configKey={} knowledgeBaseId={}", configKey, resourceId, e);
            return null;
        }
    }

    /** 配置中心单键 JSON 读取；失败不中断检索，WARN 后返回 null。 */
    private static JsonNode readJsonQuietly(ConfigService configService, Long tenantId, Long workspaceId,
                                            String resourceType, Long resourceId, String configKey) {
        try {
            return configService.getJson(tenantId, workspaceId, resourceType, resourceId, configKey);
        } catch (Exception e) {
            log.warn("配置中心读取失败，回退兜底默认值 configKey={} knowledgeBaseId={}", configKey, resourceId, e);
            return null;
        }
    }
}
