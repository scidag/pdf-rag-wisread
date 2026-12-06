package com.wisread.configcenter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wisread.configcenter.service.ConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * 配置失效广播订阅者。
 * 订阅频道 wisread:config:changed，收到消息后委托 {@link ConfigService} 失效对应本地缓存条目；
 * 处理失败在 ConfigService 内 WARN + 计数，等待本地 TTL 兜底，不影响订阅容器。
 */
@Component
public class ConfigChangeSubscriber implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(ConfigChangeSubscriber.class);

    private final ConfigService configService;
    private final ObjectMapper objectMapper;

    public ConfigChangeSubscriber(ConfigService configService, ObjectMapper objectMapper) {
        this.configService = configService;
        this.objectMapper = objectMapper;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            // 发布端使用 StringRedisTemplate（值序列化为 UTF-8 JSON 文本）
            String body = message == null ? null : new String(message.getBody(), StandardCharsets.UTF_8);
            configService.onConfigChangedMessage(body);
        } catch (Exception e) {
            // 兜底防御：订阅回调任何异常不得中断容器
            log.warn("配置失效广播回调异常", e);
        }
    }
}
