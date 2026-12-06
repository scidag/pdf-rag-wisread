package com.wisread.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;

/**
 * 跨端会话吊销事件订阅（需求文档 2.3 跨端会话吊销，SaaS 阶段三）。
 *
 * <p>平台端执行用户/租户禁用后，以 Redis 原生命道 {@code wisread:auth:revoke}
 * 发布吊销事件（payload JSON：userId、tenantId、source、reason）。PC 端订阅后
 * 吊销该用户全部刷新会话（revokeAll + 清除会话哈希/前次令牌索引）。
 * Access Token 为无状态 JWT，无法逐一拉黑，由 JwtAuthenticationFilter 的
 * users.status 实时校验兜底；本事件用于刷新令牌链路的即时失效（加速入口）。
 */
@Configuration
public class AuthRevokeEventSubscriber {

    private static final Logger log = LoggerFactory.getLogger(AuthRevokeEventSubscriber.class);

    /** 跨端共享吊销事件通道（三端原生命道名一致；租户端/平台端 keyPrefix 对该通道豁免）。 */
    public static final String CHANNEL = "wisread:auth:revoke";

    private final UserSessionStore userSessionStore;
    private final ObjectMapper objectMapper;

    public AuthRevokeEventSubscriber(UserSessionStore userSessionStore, ObjectMapper objectMapper) {
        this.userSessionStore = userSessionStore;
        this.objectMapper = objectMapper;
    }

    @Bean
    public RedisMessageListenerContainer authRevokeListenerContainer(RedisConnectionFactory connectionFactory) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener((message, pattern) -> handle(
            new String(message.getBody(), StandardCharsets.UTF_8)), new ChannelTopic(CHANNEL));
        log.info("跨端会话吊销事件订阅已启动 channel={}", CHANNEL);
        return container;
    }

    private void handle(String message) {
        try {
            JsonNode json = objectMapper.readTree(message);
            JsonNode userIdNode = json.get("userId");
            if (userIdNode == null || !userIdNode.canConvertToLong()) {
                log.warn("跨端吊销事件缺少 userId，忽略 message={}", message);
                return;
            }
            Long userId = userIdNode.asLong();
            userSessionStore.revokeAll(userId);
            log.warn("跨端吊销事件已处理：吊销该用户全部刷新会话 userId={} tenantId={} source={} reason={}",
                userId, json.path("tenantId").asText(null), json.path("source").asText(null),
                json.path("reason").asText(null));
        } catch (Exception e) {
            log.error("跨端吊销事件处理失败 message={}", message, e);
        }
    }
}
