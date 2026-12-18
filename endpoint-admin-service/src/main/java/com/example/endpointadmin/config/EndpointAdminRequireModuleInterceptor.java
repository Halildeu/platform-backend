package com.example.endpointadmin.config;

import com.example.commonauth.openfga.OpenFgaAuthzService;
import com.example.commonauth.openfga.RequireModule;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

public class EndpointAdminRequireModuleInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(EndpointAdminRequireModuleInterceptor.class);

    private final OpenFgaAuthzService authzService;

    public EndpointAdminRequireModuleInterceptor(OpenFgaAuthzService authzService) {
        this.authzService = authzService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return true;
        }

        RequireModule annotation = handlerMethod.getMethodAnnotation(RequireModule.class);
        if (annotation == null) {
            annotation = handlerMethod.getBeanType().getAnnotation(RequireModule.class);
        }
        if (annotation == null) {
            return true;
        }
        if (!authzService.isEnabled()) {
            if (authzService.isConfiguredEnabled()) {
                // Authorization is switched on but the OpenFGA client could not be built.
                // That is an outage, not "authorization off": deny instead of waving the
                // request through.
                log.error("Endpoint admin authz denied: OpenFGA is enabled in configuration but its client is unavailable ({})",
                        handlerMethod.getMethod().getName());
                writeForbidden(response);
                return false;
            }
            return true;
        }

        String userId = extractUserId();
        if (userId == null) {
            log.warn("Endpoint admin authz denied: missing authenticated user for {}", handlerMethod.getMethod().getName());
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"unauthorized\",\"message\":\"Authentication required\"}");
            return false;
        }

        // platform-k8s-gitops#2556: a revoked grant must stop on the first new request.
        // The shared check cache keeps a positive answer for its TTL and is never told
        // about revocations made through permission-service, so this gate asks OpenFGA
        // on every request (cache-bypassing, HIGHER_CONSISTENCY, bounded, fail-closed).
        OpenFgaAuthzService.CheckResult decision = authzService.checkPrincipalFreshResult(
                "user:" + userId, annotation.relation(), "module", annotation.value());
        if (decision == null || !decision.allowed()) {
            log.info("endpoint-admin.authz user={} relation={} object=module:{} allowed=false reason={}",
                    userId, annotation.relation(), annotation.value(),
                    decision == null ? "no_decision" : decision.reason());
            writeForbidden(response);
            return false;
        }

        return true;
    }

    private static void writeForbidden(HttpServletResponse response) throws java.io.IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"forbidden\",\"message\":\"Access denied\"}");
    }

    private String extractUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        if (principal instanceof Jwt jwt) {
            Object userIdClaim = jwt.getClaim("userId");
            if (userIdClaim != null) {
                return String.valueOf(userIdClaim);
            }
            return jwt.getSubject();
        }
        if (principal instanceof String value && !"anonymousUser".equals(value)) {
            return value;
        }
        return null;
    }
}
