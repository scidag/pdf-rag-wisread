package com.wisread.config;

import com.wisread.configcenter.ConfigChangeSubscriber;
import com.wisread.configcenter.service.ConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Redis 基础设施配置。
 * 当前承载配置中心的失效广播订阅（频道 wisread:config:changed）：
 * 连接中断时容器自动重连，订阅期间异常不影响应用启动（降级为本地 TTL 兜底）。
 */
@Configuration
public class RedisConfig {

    private static final Logger log = LoggerFactory.getLogger(RedisConfig.class);

    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(
            RedisConnectionFactory connectionFactory, ConfigChangeSubscriber configChangeSubscriber) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(configChangeSubscriber, new ChannelTopic(ConfigService.CHANNEL_CONFIG_CHANGED));
        log.info("配置中心失效广播订阅已注册 channel={}", ConfigService.CHANNEL_CONFIG_CHANGED);
        return container;
    }
}
