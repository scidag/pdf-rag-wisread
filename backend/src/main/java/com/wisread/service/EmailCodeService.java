package com.wisread.service;

/**
 * 邮箱验证码服务。
 * 负责注册验证码的生成、发送（限频）与一次性校验，验证码存于 Redis（10 分钟有效）。
 */
public interface EmailCodeService {

    /**
     * 向指定邮箱发送 6 位数字验证码。
     * 同一邮箱 60 秒内仅允许发送一次（Redis SETNX 限频，超限抛 429）；
     * devMode=true 时不真实发信，验证码仅打日志（邮箱脱敏）。
     *
     * @param email 收件邮箱
     * @throws com.wisread.exception.ApiException 429 发送过于频繁；500 邮件发送失败
     */
    void sendCode(String email);

    /**
     * 校验验证码：匹配成功后立即删除（一次性）；已过期或不匹配抛 400。
     *
     * @param email 邮箱
     * @param code  用户提交的验证码
     * @return 校验通过返回 true
     * @throws com.wisread.exception.ApiException 400 验证码错误或已过期
     */
    boolean verifyCode(String email, String code);
}
