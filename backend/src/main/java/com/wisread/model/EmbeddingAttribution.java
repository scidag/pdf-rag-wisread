package com.wisread.model;

/**
 * Embedding 调用的用量归属（SaaS 阶段二配额计量，需求文档 10.3）。
 *
 * <p>为什么：文档处理等异步链路按规范从父文档行取租户/空间值（而非依赖
 * TenantContext——定时卡死恢复等系统路径无请求上下文），随调用显式传入，
 * 保证 usage_logs 的全链路归属（tenant/workspace/KB/project）准确。
 * 请求线程调用方（问答/记忆等）可不传，实现回退 {@code TenantContext}。
 *
 * @param tenantId        租户 id（可空）
 * @param workspaceId     工作空间 id（可空）
 * @param knowledgeBaseId 知识库链归属（可空）
 * @param projectId       项目链归属（可空）
 */
public record EmbeddingAttribution(Long tenantId, Long workspaceId, Long knowledgeBaseId, Long projectId) {
}
