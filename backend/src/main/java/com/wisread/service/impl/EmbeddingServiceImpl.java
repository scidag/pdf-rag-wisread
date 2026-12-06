package com.wisread.service.impl;

import com.alibaba.cloud.ai.dashscope.embedding.DashScopeEmbeddingOptions;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.model.EmbeddingAttribution;
import com.wisread.quota.QuotaDefaults;
import com.wisread.quota.QuotaService;
import com.wisread.quota.UsageRecord;
import com.wisread.service.EmbeddingService;
import com.wisread.service.TokenCounter;
import com.wisread.tenant.TenantContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 文本向量化服务的实现。
 * 实现要点：基于 Spring AI 的 {@link EmbeddingModel} 调用远端 Embedding 模型；
 * 批量大小来自配置中心 A19（a19_embedding_batch_size，平台为主，未配置时兜底 20/批）；
 * 模型名来自配置文件（默认 qwen3.7-text-embedding-flash，可用
 * {@code spring.ai.dashscope.embedding.options.model} 覆盖）；
 * 每批完成后通过配额引擎 {@link QuotaService#recordUsage} 计量 embedding_tokens
 * 实际用量（usage_logs 带 token_type=EMBEDDING 与全链路归属，output 为 0）。
 */
@Service
public class EmbeddingServiceImpl implements EmbeddingService {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingServiceImpl.class);

    // 单次请求最多携带的文本条数（A19 配置缺失时的内置兜底，避免单次请求体过大或超出模型批量上限）
    private static final int FALLBACK_BATCH_SIZE = 20;

    private final EmbeddingModel embeddingModel;
    private final TokenCounter tokenCounter;
    private final ConfigService configService;
    private final QuotaService quotaService;
    private final String embeddingModelName;

    public EmbeddingServiceImpl(
            EmbeddingModel embeddingModel,
            TokenCounter tokenCounter,
            ConfigService configService,
            QuotaService quotaService,
            @Value("${spring.ai.dashscope.embedding.options.model:qwen3.7-text-embedding-flash}") String embeddingModelName
    ) {
        this.embeddingModel = embeddingModel;
        this.tokenCounter = tokenCounter;
        this.configService = configService;
        this.quotaService = quotaService;
        this.embeddingModelName = embeddingModelName;
    }

    /**
     * 批量向量化文本。
     * 为什么分批：Embedding 模型对单次批量大小有限制且批量请求更省时（批大小读配置中心 A19）；
     * 为什么计量：需求文档 10.3/10.4 —— 预检不能替代实际计量，每批调用完成后记录 embedding_tokens
     * 实际用量，记录失败由 recordUsage 内部告警兜底，不影响主流程。
     */
    public List<float[]> embed(List<String> texts, Long userId, EmbeddingAttribution attribution) {
        return doEmbed(texts, userId, attribution, null);
    }

    /**
     * 指定模型版本（A13 影子重建）：{@code modelName} 与运行时默认一致时等价 {@link #embed}；
     * 否则通过 DashScope 请求级 options 覆盖模型，计量日志使用实际模型名。
     */
    public List<float[]> embedWithModel(List<String> texts, String modelName, Long userId,
                                        EmbeddingAttribution attribution) {
        return doEmbed(texts, userId, attribution, modelName);
    }

    /**
     * 批量向量化统一实现。
     * 为什么分批：Embedding 模型对单次批量大小有限制且批量请求更省时（批大小读配置中心 A19）；
     * 为什么计量：需求文档 10.3/10.4 —— 预检不能替代实际计量，每批调用完成后记录 embedding_tokens
     * 实际用量，记录失败由 recordUsage 内部告警兜底，不影响主流程。
     *
     * @param modelOverride 目标模型名；null 或等于运行时默认模型时走默认链路（A13 影子重建覆盖）
     */
    private List<float[]> doEmbed(List<String> texts, Long userId, EmbeddingAttribution attribution,
                                  String modelOverride) {
        long startNanos = System.nanoTime();
        boolean modelOverridden = modelOverride != null && !modelOverride.equals(embeddingModelName);
        String effectiveModel = modelOverridden ? modelOverride : embeddingModelName;
        // A19 批量大小：平台为主（租户无覆盖时经 ConfigService 自然回平台层），未配置/非法时兜底 20
        // 归属优先级：异步流水线显式传入（父文档行取值）→ TenantContext（请求线程）→ 平台层
        Long configTenantId = attribution != null ? attribution.tenantId() : TenantContext.getTenantId();
        Long a19BatchSize = configService.getLong(configTenantId, null, null, null,
                ConfigKeyRegistry.A19_EMBEDDING_BATCH_SIZE.configKey());
        int batchSize = a19BatchSize != null && a19BatchSize > 0 ? a19BatchSize.intValue() : FALLBACK_BATCH_SIZE;

        // 用量归属：请求线程从 TenantContext 取；异步链路无上下文时归属留空（tenant/workspace 为 null，
        // 仅影响对账粒度不影响主流程），有文档行的调用方（处理流水线）已通过 attribution 显式传入
        TenantContext.WorkspaceContext context = TenantContext.get();
        Long tenantId = attribution != null ? attribution.tenantId()
                : (context != null ? context.tenantId() : null);
        Long workspaceId = attribution != null ? attribution.workspaceId()
                : (context != null ? context.workspaceId() : null);
        // 链路关联 id：TraceIdFilter 写入 MDC，异步任务由 TaskDecorator 复制；无则留空
        String requestId = MDC.get("traceId");

        List<float[]> embeddings = new ArrayList<>(texts.size());
        // 以 batchSize 为步长切片，逐批调用模型
        try {
            for (int i = 0; i < texts.size(); i += batchSize) {
                List<String> batch = texts.subList(i, Math.min(i + batchSize, texts.size()));
                embeddings.addAll(modelOverridden
                        ? embedBatchWithModel(batch, modelOverride)
                        : embeddingModel.embed(batch));
                // 估算本批输入 token 并经配额引擎计量落库（usage_logs，token_type=EMBEDDING）
                int inputTokens = batch.stream().mapToInt(tokenCounter::count).sum();
                quotaService.recordUsage(new UsageRecord(
                        userId,
                        tenantId,
                        workspaceId,
                        attribution != null ? attribution.knowledgeBaseId() : null,
                        attribution != null ? attribution.projectId() : null,
                        requestId,
                        QuotaDefaults.TOKEN_TYPE_EMBEDDING,
                        effectiveModel,
                        inputTokens,
                        0));
                log.debug("Embedding 批次完成 userId={} batchIndex={} batchSize={} inputTokens={} a19BatchSize={} model={}",
                        userId, i / batchSize, batch.size(), inputTokens, batchSize, effectiveModel);
            }
        } catch (Exception exception) {
            log.error("Embedding 调用失败 userId={} total={} completed={} model={} batchSize={}",
                    userId, texts.size(), embeddings.size(), effectiveModel, batchSize, exception);
            throw exception;
        }
        log.info("向量化完成 userId={} texts={} model={} batchSize={} costMs={}",
                userId, texts.size(), effectiveModel, batchSize, (System.nanoTime() - startNanos) / 1_000_000);
        return embeddings;
    }

    /** 按请求覆盖模型的单批调用：DashScope 请求级 options 指定目标模型。 */
    private List<float[]> embedBatchWithModel(List<String> batch, String modelName) {
        EmbeddingResponse response = embeddingModel.call(new EmbeddingRequest(
                batch,
                DashScopeEmbeddingOptions.builder().withModel(modelName).build()));
        List<float[]> results = new ArrayList<>(batch.size());
        for (Embedding embedding : response.getResults()) {
            results.add(embedding.getOutput());
        }
        return results;
    }
}
