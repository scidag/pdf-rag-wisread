package com.wisread.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 邮件发送配置（wisread.mail）。
 *
 * <p>用于邮箱验证码发信（SaaS 阶段一注册流程）。{@code devMode=true}（默认）
 * 时不真实发信，验证码仅打印日志；{@code devMode=false} 时按 host/port/username/password
 * 构建 JavaMailSender 真实发信。
 */
@ConfigurationProperties(prefix = "wisread.mail")
public class WisreadMailProperties {

    /** SMTP 服务器地址；devMode=true 时无需配置。 */
    private String host;

    /** SMTP 端口，默认 587（STARTTLS）。 */
    private int port = 587;

    /** SMTP 认证用户名。 */
    private String username;

    /** SMTP 认证密码（授权码）。 */
    private String password;

    /** 发件人地址（如 noreply@wisread.com），应与 username 一致或为其别名。 */
    private String from;

    /** 开发模式开关：true 时不真实发信，验证码仅打日志；生产必须为 false。 */
    private boolean devMode = true;

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getFrom() {
        return from;
    }

    public void setFrom(String from) {
        this.from = from;
    }

    public boolean isDevMode() {
        return devMode;
    }

    public void setDevMode(boolean devMode) {
        this.devMode = devMode;
    }
}
