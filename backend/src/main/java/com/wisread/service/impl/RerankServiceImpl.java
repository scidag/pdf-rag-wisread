package com.wisread.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.service.RerankService;

import com.wisread.model.ChunkSearchResult;
import com.wisread.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 重排服务实现（RerankServiceImpl）。
 *
 * <p>占位实现（TODO）：当前尚未接入真正的重排模型（如 cross-encoder），仅做简单截断，
 * 取向量召回候选的前 topN 个作为最终结果。后续应替换为按语义相关性重排序的实现，
 * 以在保持召回广度的同时提升精排质量。
 *
 * <p>SaaS 阶段二 A8（a8_rerank_params，TENANT/KB/PROJECT）接线：开关与截断数从配置中心读取，
 * 读取失败回退 yml（wisread.retrieval.rerank-k）。本服务位于项目链重排点，调用方
 * （ChatServiceImpl）未传资源上下文，故按租户级读取（PROJECT 级覆盖暂不生效）；
 * 知识库链的 rerank 开关与截断由 KnowledgeRetrievalPipeline 按 A8 配置处理。
 * 平台尚未提供真实 Rerank 能力：租户关闭开关时完全不截断，占位降级仅首次调用 WARN 提示。
 */
@Service
public class RerankServiceImpl implements RerankService {

    private static final Logger log = LoggerFactory.getLogger(RerankServiceImpl.class);

    /** 占位降级提示只 WARN 一次，避免每次检索刷日志。 */
    private static final AtomicBoolean PLACEHOLDER_WARNED = new AtomicBoolean(false);

    /** A8 配置读取失败时的 yml 兜底截断数。 */
    @Value("${wisread.retrieval.rerank-k:3}")
    private int rerankK;

    private final ConfigService configService;

    public RerankServiceImpl(ConfigService configService) {
        this.configService = configService;
    }

    /**
     * 重排候选块。
     *
     * <p>当前实现为占位逻辑：A8 配置 enabled=false 时直接返回全部候选（不截断）；
     * enabled=true（默认）时保留前 topN 个候选（依赖向量召回的近似排序），未做真实重排。
     */
    public List<ChunkSearchResult> rerank(String query, List<ChunkSearchResult> candidates) {
        if (PLACEHOLDER_WARNED.compareAndSet(false, true)) {
            log.warn("Rerank 为占位实现（平台暂未提供真实重排模型），仅按 A8 配置截断候选");
        }
        // A8 配置中心读取（租户级；读取失败回退 yml rerankK 与默认开启）
        boolean enabled = true;
        int topN = rerankK;
        TenantContext.WorkspaceContext context = TenantContext.get();
        try {
            JsonNode params = configService.getJson(
                    context == null ? null : context.tenantId(),
                    context == null ? null : context.workspaceId(),
                    null, null,
                    ConfigKeyRegistry.A8_RERANK_PARAMS.configKey());
            if (params != null) {
                enabled = params.path("enabled").asBoolean(true);
                if (params.hasNonNull("topN") && params.get("topN").isNumber()) {
                    topN = params.get("topN").asInt();
                }
            }
        } catch (Exception e) {
            log.warn("A8 rerank 参数读取失败，回退 yml 兜底 rerankK={}", rerankK, e);
        }
        if (!enabled) {
            log.debug("A8 rerank 开关关闭，跳过截断 candidates={}", candidates.size());
            return candidates;
        }
        log.debug("A8 rerank 占位截断 topN={} before={}", topN, candidates.size());
        // 占位：仅截前 topN 个，待接入真实重排模型
        return candidates.stream().limit(Math.max(topN, 0)).toList();
    }
}
