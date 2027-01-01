package com.example.siteops.channel;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.client.RestClient;

@Configuration
@EnableConfigurationProperties(WahaProperties.class)
public class ChannelConfig {

    private static final int CONNECT_TIMEOUT_MS = 3_000;
    private static final int READ_TIMEOUT_MS = 15_000;

    private final WahaProperties properties;

    public ChannelConfig(WahaProperties properties) {
        this.properties = properties;
    }

    @PostConstruct
    void failFastWhenHalfConfigured() {
        if (properties.enabled()) {
            properties.requireComplete();
        }
    }

    @Bean
    RestClient wahaRestClient(RestClient.Builder builder) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_MS);
        factory.setReadTimeout(READ_TIMEOUT_MS);
        String baseUrl = properties.baseUrl() == null || properties.baseUrl().isBlank()
                // Never called while disabled; a resolvable-nowhere name makes a mistake loud.
                ? "http://waha.invalid"
                : properties.baseUrl();
        return builder
                .baseUrl(baseUrl)
                .defaultHeader("X-Api-Key", properties.apiKey() == null ? "" : properties.apiKey())
                .requestFactory(factory)
                .build();
    }

    /**
     * Drives the two queues. Separate from the channel switch so the workers
     * can be stopped while messages are still being received and stored.
     */
    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "site-ops.waha.polling-enabled", havingValue = "true", matchIfMissing = true)
    static class Polling {

        private final WahaProperties properties;
        private final InboundProcessor processor;
        private final OutboundSender sender;
        private final DailyDigest digest;

        Polling(WahaProperties properties, InboundProcessor processor, OutboundSender sender,
                DailyDigest digest) {
            this.digest = digest;
            this.properties = properties;
            this.processor = processor;
            this.sender = sender;
        }

        @Scheduled(fixedDelayString = "${site-ops.waha.poll-interval-ms:1000}")
        void tick() {
            if (!properties.enabled()) {
                return;
            }
            processor.runOnce();
            sender.runOnce();
        }

        @Scheduled(fixedDelayString = "${site-ops.digest.check-interval-ms:60000}")
        void digestTick() {
            if (!properties.enabled()) {
                return;
            }
            digest.runOnce();
        }
    }
}
