package com.example.endpointadmin.config;

import com.example.endpointadmin.security.RevokedAgentAccessAuditFilter;
import com.example.endpointadmin.security.RevokedAgentAccessAuditor;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.filter.OrderedFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * BE-014 — registers the request-end writer of revoked-identity audit events for the agent
 * paths (HMAC {@code /api/v1/agent/*}, mTLS {@code /api/v1/endpoint-agent/*}). Ordered right
 * after the request-context filter (so the attempts marked during authentication are visible on
 * the request) and before Spring Security, so it runs last on the way out.
 */
@Configuration
@ConditionalOnPrimaryEndpointPlane
public class RevokedAgentAccessAuditConfig {

    @Bean
    FilterRegistrationBean<RevokedAgentAccessAuditFilter> revokedAgentAccessAuditFilter(RevokedAgentAccessAuditor auditor) {
        FilterRegistrationBean<RevokedAgentAccessAuditFilter> reg =
                new FilterRegistrationBean<>(new RevokedAgentAccessAuditFilter(auditor));
        reg.setName("revokedAgentAccessAuditFilter");
        reg.addUrlPatterns("/api/v1/agent/*", "/api/v1/endpoint-agent/*");
        // OrderedRequestContextFilter runs at REQUEST_WRAPPER_FILTER_MAX_ORDER - 105
        reg.setOrder(OrderedFilter.REQUEST_WRAPPER_FILTER_MAX_ORDER - 104);
        return reg;
    }
}
