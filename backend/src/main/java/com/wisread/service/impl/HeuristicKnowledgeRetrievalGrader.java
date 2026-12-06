package com.wisread.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.entity.KnowledgeBase;
import com.wisread.model.ChunkSearchResult;
import com.wisread.model.GradeResult;
import com.wisread.service.KnowledgeRetrievalGrader;
import com.wisread.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 检索充分性启发式评估器（v0，纯启发式，不调 LLM、零额外延迟）。
 *
 * <p>固定判定顺序（spec 4.2.4，串行 guard 消除规则排列歧义）：
 * <ol>
 *   <li>候选为空 → NO_HITS（不充分，尝试补检）；</li>
 *   <li>库内已索引 chunk 总数 ≤ L → SMALL_CORPUS（跳过补检；豁免 ≠ 充分）；</li>
 *   <li>候选数 &lt; L → LOW_HITS（不充分，尝试补检）；</li>
 *   <li>top1 相似度 &lt; 弱命中线 → WEAK_TOP_HIT（不充分，尝试补检）；</li>
 *   <li>其余 → SUFFICIENT。</li>
 * </ol>
 *
 * <p>弱命中判定说明：候选已过阈值过滤（distance ≤ 1 - threshold），弱命中只能用
 * "阈值 + 余量（margin）"判定比阈值好不了多少的边际命中；阈值未配置时退回
 * 绝对兜底线（weakTopAbsolute）。相似度 = 1 - 余弦距离，与管线口径一致，禁止第二种换算。
 * 阈值取 A7 生效值（与过滤同源），保证评估口径与过滤口径一致。
 *
 * <p>小库豁免优先于弱命中：库内语料已全部参与检索判定时，换检索角度也不会带来新候选。
 * L = min(单轮口径上限 K, lowHitsMin)，K 由单轮口径定义（rerank 截断生效时 = topN，否则 = topK）。
 *
 * <p>SaaS 阶段二接线（TENANT/KB 层级）：
 * <ul>
 *   <li>A10（a10_sufficiency_params）lowHitsMin / weakTopMargin / weakTopAbsolute，
 *       配置中心优先，读取失败回退 yml（wisread.knowledge.agent.grader.*）；</li>
 *   <li>A6/A7/A8 生效口径复用 {@link KnowledgeRetrievalPipeline#loadParams}（与过滤同源），
 *       fallbackTopK 回退取 A9 的 fallbackTopK，再回退 yml（wisread.knowledge.agent.fallback-top-k）。</li>
 * </ul>
 */
@Service
public class HeuristicKnowledgeRetrievalGrader implements KnowledgeRetrievalGrader {

    private static final Logger log = LoggerFactory.getLogger(HeuristicKnowledgeRetrievalGrader.class);

    /** A10 配置读取失败时的 yml 兜底（与 a10 内置默认一致）。 */
    private final int lowHitsMin;         // LOW_HITS 下限 L 的上限之一（默认 3）
    private final double weakTopMargin;   // 弱命中余量（默认 0.05）
    private final double weakTopAbsolute; // 未配置阈值时的绝对兜底线（默认 0.5）
    /** A9 fallbackTopK 读取失败时的 yml 兜底（知识库未配置 topK 时的回退默认值）。 */
    private final int fallbackTopK;

    private final ConfigService configService;

    public HeuristicKnowledgeRetrievalGrader(
            @Value("${wisread.knowledge.agent.grader.low-hits-min:3}") int lowHitsMin,
            @Value("${wisread.knowledge.agent.grader.weak-top-margin:0.05}") double weakTopMargin,
            @Value("${wisread.knowledge.agent.grader.weak-top-absolute:0.5}") double weakTopAbsolute,
            @Value("${wisread.knowledge.agent.fallback-top-k:10}") int fallbackTopK,
            ConfigService configService
    ) {
        this.lowHitsMin = lowHitsMin;
        this.weakTopMargin = weakTopMargin;
        this.weakTopAbsolute = weakTopAbsolute;
        this.fallbackTopK = fallbackTopK;
        this.configService = configService;
    }

    @Override
    public GradeResult grade(List<ChunkSearchResult> candidates, KnowledgeBase knowledgeBase, long indexedChunkCount) {
        // SaaS 阶段二：A10 充分性阈值（配置中心优先，yml 兜底）+ 与过滤同源的 A6/A7/A8 生效口径
        SufficiencyParams sufficiency = resolveSufficiencyParams(knowledgeBase);
        KnowledgeRetrievalPipeline.RetrievalParams params =
                KnowledgeRetrievalPipeline.loadParams(configService, knowledgeBase, sufficiency.fallbackTopK());

        // 固定判定顺序：空 → 小库豁免 → 命中不足 → 弱命中 → 充分
        if (candidates == null || candidates.isEmpty()) {
            return new GradeResult(false, GradeResult.Reason.NO_HITS);
        }
        int singleRoundCap = params.singleRoundCap();
        int lowHitsBar = Math.min(singleRoundCap, sufficiency.lowHitsMin());
        if (indexedChunkCount <= lowHitsBar) {
            // 小库豁免：跳过补检（语义是"补检无新增收益"，不是"结果充分"）
            return new GradeResult(false, GradeResult.Reason.SMALL_CORPUS);
        }
        if (candidates.size() < lowHitsBar) {
            return new GradeResult(false, GradeResult.Reason.LOW_HITS);
        }
        double top1Similarity = 1 - candidates.get(0).distance();
        Double filterThreshold = params.similarityThreshold();
        double weakLine = filterThreshold != null
                ? Math.min(filterThreshold + sufficiency.weakTopMargin(), 1.0)
                : sufficiency.weakTopAbsolute();
        if (top1Similarity < weakLine) {
            return new GradeResult(false, GradeResult.Reason.WEAK_TOP_HIT);
        }
        if (log.isDebugEnabled()) {
            log.debug("检索充分性判定 knowledgeBaseId={} hits={} top1Similarity={} weakLine={} reason=SUFFICIENT",
                    knowledgeBase.getId(), candidates.size(), top1Similarity, weakLine);
        }
        return new GradeResult(true, GradeResult.Reason.SUFFICIENT);
    }

    /** A10 生效阈值（配置中心优先，读取失败逐字段回退 yml 兜底）。 */
    private record SufficiencyParams(int lowHitsMin, double weakTopMargin, double weakTopAbsolute, int fallbackTopK) {
    }

    /**
     * 解析 A10（a10_sufficiency_params，TENANT/KB 层级，KB 级覆盖带 kbId）：
     * 配置中心优先；读取失败或字段缺失逐字段回退 yml 兜底。
     */
    private SufficiencyParams resolveSufficiencyParams(KnowledgeBase knowledgeBase) {
        JsonNode node = null;
        TenantContext.WorkspaceContext context = TenantContext.get();
        try {
            node = configService.getJson(
                    context == null ? null : context.tenantId(),
                    context == null ? null : context.workspaceId(),
                    ConfigScope.RESOURCE_TYPE_KB,
                    knowledgeBase.getId(),
                    ConfigKeyRegistry.A10_SUFFICIENCY_PARAMS.configKey());
        } catch (Exception e) {
            log.warn("A10 充分性阈值读取失败，回退 yml 兜底 knowledgeBaseId={}", knowledgeBase.getId(), e);
        }
        int lowHitsMin = node == null
                ? this.lowHitsMin
                : (int) node.path("lowHitsMin").asLong(this.lowHitsMin);
        double weakTopMargin = node == null
                ? this.weakTopMargin
                : node.path("weakTopMargin").asDouble(this.weakTopMargin);
        double weakTopAbsolute = node == null
                ? this.weakTopAbsolute
                : node.path("weakTopAbsolute").asDouble(this.weakTopAbsolute);
        int fallbackTopK = resolveFallbackTopK(context, knowledgeBase);
        log.debug("A10 充分性阈值已解析 knowledgeBaseId={} lowHitsMin={} weakTopMargin={} weakTopAbsolute={} configCenterHit={}",
                knowledgeBase.getId(), lowHitsMin, weakTopMargin, weakTopAbsolute, node != null);
        return new SufficiencyParams(Math.max(lowHitsMin, 1), weakTopMargin, weakTopAbsolute, Math.max(fallbackTopK, 1));
    }

    /**
     * fallbackTopK 兜底链：A9 配置中心（TENANT/KB）优先，读取失败回退 yml
     * （wisread.knowledge.agent.fallback-top-k）。
     */
    private int resolveFallbackTopK(TenantContext.WorkspaceContext context, KnowledgeBase knowledgeBase) {
        try {
            JsonNode a9 = configService.getJson(
                    context == null ? null : context.tenantId(),
                    context == null ? null : context.workspaceId(),
                    ConfigScope.RESOURCE_TYPE_KB,
                    knowledgeBase.getId(),
                    ConfigKeyRegistry.A9_AGENTIC_PARAMS.configKey());
            if (a9 != null && a9.hasNonNull("fallbackTopK") && a9.get("fallbackTopK").isNumber()) {
                return Math.max(a9.get("fallbackTopK").asInt(), 1);
            }
        } catch (Exception e) {
            log.warn("A9 fallbackTopK 读取失败，回退 yml 兜底 knowledgeBaseId={}", knowledgeBase.getId(), e);
        }
        return fallbackTopK;
    }
}
