package com.wisread.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.util.Properties;

/**
 * 邮件发送器配置。
 *
 * <p>{@code wisread.mail.dev-mode=true}（默认）时不创建 JavaMailSender Bean，
 * 邮箱验证码服务不真实发信（验证码仅打日志），避免无 SMTP 配置时启动报错；
 * {@code dev-mode=false} 时按 {@link WisreadMailProperties} 构建 SMTP + STARTTLS 的
 * {@link JavaMailSenderImpl}。
 */
@Configuration
public class MailSenderConfig {

    @Bean
    @ConditionalOnProperty(prefix = "wisread.mail", name = "dev-mode", havingValue = "false")
    public JavaMailSender javaMailSender(WisreadMailProperties properties) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(properties.getHost());
        sender.setPort(properties.getPort());
        sender.setUsername(properties.getUsername());
        sender.setPassword(properties.getPassword());
        sender.setDefaultEncoding("UTF-8");
        Properties props = sender.getJavaMailProperties();
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.starttls.enable", "true");
        // 连接/读写超时：避免 SMTP 不可用时线程长时间阻塞
        props.put("mail.smtp.connectiontimeout", "5000");
        props.put("mail.smtp.timeout", "10000");
        props.put("mail.smtp.writetimeout", "10000");
        return sender;
    }
}
