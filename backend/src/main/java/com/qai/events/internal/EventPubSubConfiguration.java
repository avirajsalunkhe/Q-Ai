package com.qai.events.internal;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/** Subscribes to cross-instance event notifications. Redis being down only delays streams until the next poll. */
@Configuration(proxyBeanMethods = false)
class EventPubSubConfiguration {

    @Bean
    RedisMessageListenerContainer eventNotificationListener(
        RedisConnectionFactory connectionFactory,
        EventNotifier notifier
    ) {
        RedisMessageListenerContainer container =
            new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener((message, pattern) -> {
            UUID projectId = EventNotifier.projectOf(
                new String(message.getBody(), StandardCharsets.UTF_8)
            );
            if (projectId != null) {
                notifier.wakeLocal(projectId);
            }
        }, new ChannelTopic(EventNotifier.CHANNEL));
        return container;
    }
}
