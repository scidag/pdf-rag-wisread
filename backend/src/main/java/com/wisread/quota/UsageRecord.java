package com.wisread.quota;

/**
 * 一次 AI 调用的计量记录（SaaS 阶段二，需求文档 10.3）。
 * 聚合 usage_logs 插入所需的全部归属与计量字段，问答、查询改写、Embedding
 * 全链路必须携带归属信息（tenant / workspace / KB / project / requestId）。
 *
 * @param userId          调用用户 id
 * @param tenantId        租户 id
 * @param workspaceId     工作空间 id（可空）
 * @param knowledgeBaseId 知识库链归属（可空）
 * @param projectId       项目链归属（可空）
 * @param requestId       链路关联 id（traceId，可空）
 * @param tokenType       计量类型：LLM / EMBEDDING（{@link QuotaDefaults} 常量）
 * @param model           实际使用的模型名称
 * @param inputTokens     输入 token 数
 * @param outputTokens    输出 token 数（EMBEDDING 通常为 0）
 */
public record UsageRecord(
        Long userId,
        Long tenantId,
        Long workspaceId,
        Long knowledgeBaseId,
        Long projectId,
        String requestId,
        String tokenType,
        String model,
        int inputTokens,
        int outputTokens
) {
}
