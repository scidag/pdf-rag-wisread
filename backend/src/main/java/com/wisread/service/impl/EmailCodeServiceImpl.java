package com.wisread.service.impl;

import com.wisread.config.WisreadMailProperties;
import com.wisread.exception.ApiException;
import com.wisread.service.EmailCodeService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;

/**
 * 邮箱验证码服务实现（Redis 存储）。
 *
 * <p>Redis key 约定：
 * <ul>
 *   <li>验证码：{@code auth:email-code:{email}}，TTL 10 分钟，校验成功即删除（一次性）；</li>
 *   <li>限频：{@code auth:email-code-limit:{email}}，SETNX + TTL 60 秒，防刷。</li>
 * </ul>
 *
 * <p>devMode=true（默认）不真实发信，验证码打日志（邮箱脱敏）；
 * devMode=false 走 JavaMailSender 发送简单文本邮件，发送失败记录 ERROR 并删除已存验证码，
 * 避免用户拿到“收不到邮件”的验证码。
 */
@Service
public class EmailCodeServiceImpl implements EmailCodeService {

    private static final Logger log = LoggerFactory.getLogger(EmailCodeServiceImpl.class);

    // 验证码 Redis key 前缀
    private static final String CODE_KEY_PREFIX = "auth:email-code:";
    // 发送限频 Redis key 前缀
    private static final String LIMIT_KEY_PREFIX = "auth:email-code-limit:";
    // 验证码有效期：10 分钟
    private static final Duration CODE_TTL = Duration.ofMinutes(10);
    // 同一邮箱发送间隔：60 秒
    private static final Duration SEND_INTERVAL = Duration.ofSeconds(60);

    private static final SecureRandom RANDOM = new SecureRandom();

    private final StringRedisTemplate redisTemplate;
    private final WisreadMailProperties mailProperties;
    // devMode=true 时容器中无 JavaMailSender Bean，用 ObjectProvider 延迟安全获取
    private final ObjectProvider<JavaMailSender> mailSenderProvider;

    public EmailCodeServiceImpl(StringRedisTemplate redisTemplate,
                                WisreadMailProperties mailProperties,
                                ObjectProvider<JavaMailSender> mailSenderProvider) {
        this.redisTemplate = redisTemplate;
        this.mailProperties = mailProperties;
        this.mailSenderProvider = mailSenderProvider;
    }

    @Override
    public void sendCode(String email) {
        // 发送限频：SETNX + TTL 60s，命中说明 60 秒内已发送过
        Boolean acquired = redisTemplate.opsForValue()
                .setIfAbsent(LIMIT_KEY_PREFIX + email, "1", SEND_INTERVAL);
        if (!Boolean.TRUE.equals(acquired)) {
            log.warn("验证码发送限频触发：60秒内已发送过 email={}", maskEmail(email));
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "发送过于频繁，请稍后再试");
        }

        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        redisTemplate.opsForValue().set(CODE_KEY_PREFIX + email, code, CODE_TTL);

        if (mailProperties.isDevMode()) {
            // 开发模式：不真实发信，验证码打日志（邮箱脱敏）
            log.info("devMode 验证码未真实发信 email={} code={}", maskEmail(email), code);
        } else {
            try {
                JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
                if (mailSender == null) {
                    throw new IllegalStateException("JavaMailSender 未装配（dev-mode=false 时应自动创建）");
                }
                SimpleMailMessage message = new SimpleMailMessage();
                message.setFrom(mailProperties.getFrom());
                message.setTo(email);
                message.setSubject("智阅注册验证码");
                message.setText("您的验证码是：" + code + "，10 分钟内有效。如非本人操作请忽略本邮件。");
                mailSender.send(message);
            } catch (Exception e) {
                // 发送失败：回滚已存验证码并记录 ERROR（带堆栈），用户可稍后重试
                log.error("验证码邮件发送失败 email={}", maskEmail(email), e);
                redisTemplate.delete(CODE_KEY_PREFIX + email);
                throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "验证码发送失败，请稍后再试");
            }
        }
        log.info("验证码发送成功 email={}", maskEmail(email));
    }

    @Override
    public boolean verifyCode(String email, String code) {
        String stored = redisTemplate.opsForValue().get(CODE_KEY_PREFIX + email);
        if (stored == null) {
            log.warn("验证码校验失败：已过期或未发送 email={}", maskEmail(email));
            throw new ApiException(HttpStatus.BAD_REQUEST, "验证码错误或已过期");
        }
        // 常量时间比较，防时序侧信道
        if (!MessageDigest.isEqual(
                stored.getBytes(StandardCharsets.UTF_8),
                (code == null ? "" : code).getBytes(StandardCharsets.UTF_8))) {
            log.warn("验证码校验失败：不匹配 email={}", maskEmail(email));
            throw new ApiException(HttpStatus.BAD_REQUEST, "验证码错误或已过期");
        }
        // 一次性使用：校验通过立即删除
        redisTemplate.delete(CODE_KEY_PREFIX + email);
        log.info("验证码校验通过 email={}", maskEmail(email));
        return true;
    }

    /**
     * 邮箱脱敏：仅保留本地部分首字符，其余以 *** 代替（如 a***@example.com），
     * 满足安全红线（日志不得出现完整邮箱）。
     */
    private static String maskEmail(String email) {
        if (email == null || email.isBlank()) {
            return "***";
        }
        int at = email.indexOf('@');
        if (at <= 0) {
            return "***";
        }
        return email.charAt(0) + "***" + email.substring(at);
    }
}
