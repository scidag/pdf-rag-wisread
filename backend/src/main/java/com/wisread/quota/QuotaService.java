package com.wisread.quota;

import com.wisread.dto.QuotaUsageResponse;

import java.util.List;

/**
 * 配额引擎服务接口（SaaS 阶段二，需求文档 10.2 / 10.4 / 10.5）。
 * 职责：配额预检（Workspace 级 + Tenant 总级任一超限即拒绝）、
 * 实际用量计量（usage_logs 全链路归属写入与成本估算）、用量自查查询。
 * 月度周期为自然月（当月 1 号 00:00 起），不删除历史 usage_logs。
 */
public interface QuotaService {

    /**
     * 配额预检：可能消耗配额的操作执行前调用。
     * 校验 Workspace 级与 Tenant 总级两层额度（任一超限抛 {@link com.wisread.exception.QuotaExceededException}）。
     * quota_defs 无记录时回退代码内置默认额度（{@link QuotaDefaults}）；
     * quota_defs 存在但 enabled=false 时该层级视为不设限（跳过校验）。
     *
     * @param tenantId       租户 id
     * @param workspaceId    当前工作空间 id（可空；空则仅校验 Tenant 总级）
     * @param quotaKey       配额键（九个键之一）
     * @param requestedDelta 本次操作预计消耗量（如上传文件数、粗估 Token 数）
     */
    void checkQuota(Long tenantId, Long workspaceId, String quotaKey, long requestedDelta);

    /**
     * 计量：任务完成后记录实际消耗（预检不能替代实际计量）。
     * 插入 usage_logs（tokenType=LLM/EMBEDDING + 全链路归属），成本按 model_registry
     * 单价估算（每 1K token）；模型未登记时 cost 为 NULL 并告警一次。
     * 写入失败仅告警不抛出，绝不拖累 AI 主流程。
     *
     * @param record 计量记录（归属 + token 数 + 模型）
     */
    void recordUsage(UsageRecord record);

    /**
     * 查询某配额键的当前用量。
     * STOCK 键为实时水位（按租户/空间当前有效量统计）；MONTHLY 键为当月（自然月）累计。
     *
     * @param tenantId    租户 id
     * @param workspaceId 工作空间 id；null 表示租户总口径（如 workspace_count 天然为租户口径）
     * @param quotaKey    配额键
     * @return 当前用量
     */
    long getCurrentUsage(Long tenantId, Long workspaceId, String quotaKey);

    /**
     * 配额自查：返回当前 Workspace 视角全部九个键的用量与生效上限（PC 端用量页）。
     * 生效上限解析：Workspace 级定义（enabled）优先 → Tenant 总级定义（enabled）→ 内置默认。
     *
     * @param tenantId    租户 id
     * @param workspaceId 当前工作空间 id
     * @return 九个键的用量视图列表
     */
    List<QuotaUsageResponse> listWorkspaceQuotas(Long tenantId, Long workspaceId);
}
