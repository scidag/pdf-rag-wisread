package com.wisread.dto;

/**
 * 用户响应 DTO（UserResponse）。
 * 用于返回用户的基本资料信息。
 */
public record UserResponse(
        // 用户 ID
        Long id,
        // 用户名
        String username,
        // 用户邮箱
        String email,
        // 默认工作空间 ID（注册时创建的 PERSONAL Workspace；旧响应兼容 null）
        Long defaultWorkspaceId
) {
    /** 兼容旧调用方（未携带默认工作空间）。 */
    public UserResponse(Long id, String username, String email) {
        this(id, username, email, null);
    }
}
