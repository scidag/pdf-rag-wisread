package com.wisread.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

/**
 * 邮箱验证码发送请求 DTO（EmailCodeRequest）。
 * 用于注册流程向指定邮箱申请验证码。
 */
public record EmailCodeRequest(
        // 用户邮箱；不能为空且必须符合邮箱格式
        @NotBlank(message = "邮箱不能为空")
        @Email(message = "邮箱格式不正确")
        String email
) {
}
