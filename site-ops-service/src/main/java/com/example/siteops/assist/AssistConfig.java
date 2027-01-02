package com.example.siteops.assist;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
@EnableConfigurationProperties(AssistProperties.class)
public class AssistConfig {

    private static final int CONNECT_TIMEOUT_MS = 3_000;

    private final AssistProperties properties;

    public AssistConfig(AssistProperties properties) {
        this.properties = properties;
    }

    @PostConstruct
    void failFastWhenHalfConfigured() {
        if (properties.enabled()) {
            properties.requireComplete();
        }
    }

    @Bean
    RestClient assistRestClient(RestClient.Builder builder) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_MS);
        factory.setReadTimeout((int) properties.timeout().toMillis());
        String baseUrl = properties.baseUrl() == null || properties.baseUrl().isBlank()
                // Never called while disabled; a resolvable-nowhere name makes a mistake loud.
                ? "http://assist.invalid"
                : properties.baseUrl();
        return builder
                .baseUrl(baseUrl)
                .defaultHeader("Authorization", "Bearer " + (properties.token() == null ? "" : properties.token()))
                .requestFactory(factory)
                .build();
    }
}
