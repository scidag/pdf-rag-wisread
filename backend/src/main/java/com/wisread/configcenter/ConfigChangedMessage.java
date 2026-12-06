package com.wisread.configcenter;

/**
 * 配置失效广播消息（Redis pub/sub 频道 wisread:config:changed）。
 *
 * <p>维度语义（决定订阅方本地缓存失效范围）：
 * <ul>
 *   <li>{@code tenantId == null}：平台级变更，清空全部本地缓存；</li>
 *   <li>{@code tenantId != null && resourceType == null}：租户级变更，失效该租户全部条目；</li>
 *   <li>{@code resourceType != null}：资源级变更，仅失效该资源条目；</li>
 *   <li>{@code configKey}：变更的配置键，null 表示全键。</li>
 * </ul>
 */
public record ConfigChangedMessage(
        Long tenantId,
        Long workspaceId,
        String resourceType,
        Long resourceId,
        String configKey,
        Long version
) {
}
