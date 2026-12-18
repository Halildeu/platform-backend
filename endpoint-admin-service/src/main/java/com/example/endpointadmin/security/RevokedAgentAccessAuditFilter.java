package com.example.endpointadmin.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * BE-014 — writes the revoked-identity attempts a request marked, after the request was fully
 * processed: every transaction of the request has ended and released its connection, and the
 * response (the unchanged rejection) has been flushed to the client first. Registered for the
 * agent paths only, before Spring Security (see {@code RevokedAgentAccessAuditConfig}).
 */
public class RevokedAgentAccessAuditFilter extends OncePerRequestFilter {

    private final RevokedAgentAccessAuditor auditor;

    public RevokedAgentAccessAuditFilter(RevokedAgentAccessAuditor auditor) {
        this.auditor = auditor;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean completed = false;
        try {
            chain.doFilter(request, response);
            completed = true;
        } finally {
            if (auditor.hasPending(request)) {
                if (completed) {
                    // The rejection is already in the response: send it before the audit step.
                    // After an exception nothing is flushed, so the container's error handling
                    // still sets the status instead of a committed 200.
                    try {
                        response.flushBuffer();
                    } catch (IOException | RuntimeException ignored) {
                        // the client may be gone; the audit is written regardless
                    }
                }
                try {
                    auditor.writePending(request);
                } catch (RuntimeException ex) {
                    // best effort: an audit failure never changes the response or hides the
                    // request's own exception
                    logger.warn("revoked agent access audit step failed: " + ex.getClass().getSimpleName());
                }
            }
        }
    }
}
