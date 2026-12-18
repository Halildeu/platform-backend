package com.example.endpointadmin.security;

import com.example.endpointadmin.audit.AuditChainLock;
import com.example.endpointadmin.config.ConditionalOnPrimaryEndpointPlane;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.repository.EndpointAuditEventRepository;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.service.EndpointAuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * BE-014 — audit of access attempts made with a known but revoked agent identity
 * (a credential or machine certificate of a decommissioned device, an inactive
 * credential, a revoked certificate).
 *
 * <p>Two steps, so the audit never needs a second pooled connection while the
 * authentication transaction still holds one:
 * <ol>
 *   <li>{@link #markAttempt} — called inside the authentication code; only remembers the
 *       trusted device and tenant ids (read from the database rows) on the current request.
 *       No database access.</li>
 *   <li>{@link #writePending} — called by {@link RevokedAgentAccessAuditFilter} after the whole
 *       request has been processed (every transaction of the request has ended and released its
 *       connection, open-in-view is off) and after the response was flushed.</li>
 * </ol>
 *
 * <ul>
 *   <li>The event goes to the chain of the tenant that owns the device, never to the requester's.</li>
 *   <li>At most one event per device per window ({@code endpoint-admin.audit.revoked-agent-access.window},
 *       default 10 minutes): the check and the write run under the tenant chain lock.</li>
 *   <li>No credential material is recorded; the attempt is marked as not authenticated.</li>
 *   <li>Nothing here throws: the caller's rejection is exactly what it was without this audit.</li>
 * </ul>
 */
@Component
@ConditionalOnPrimaryEndpointPlane
public class RevokedAgentAccessAuditor {

    public static final String EVENT_TYPE = "AGENT_REVOKED_ACCESS_ATTEMPT";
    static final String ACTION = "AUTHENTICATE_AGENT";
    static final String ACTOR = "system:agent-authentication";
    static final String PENDING_ATTRIBUTE = RevokedAgentAccessAuditor.class.getName() + ".pending";
    private static final Duration DEFAULT_WINDOW = Duration.ofMinutes(10);
    private static final Logger log = LoggerFactory.getLogger(RevokedAgentAccessAuditor.class);

    /** Trusted ids of one attempt, taken from database rows (never from the request). */
    record PendingAttempt(UUID deviceId, UUID tenantId, String channel, String reason) {
    }

    private final EndpointAuditService auditService;
    private final EndpointAuditEventRepository auditRepository;
    private final EndpointDeviceRepository deviceRepository;
    private final AuditChainLock auditChainLock;
    private final TransactionTemplate ownTx;
    private final Clock clock;
    private final Duration window;

    public RevokedAgentAccessAuditor(EndpointAuditService auditService,
                                     EndpointAuditEventRepository auditRepository,
                                     EndpointDeviceRepository deviceRepository,
                                     AuditChainLock auditChainLock,
                                     PlatformTransactionManager transactionManager,
                                     Clock clock,
                                     @Value("${endpoint-admin.audit.revoked-agent-access.window:PT10M}") Duration window) {
        this.auditService = auditService;
        this.auditRepository = auditRepository;
        this.deviceRepository = deviceRepository;
        this.auditChainLock = auditChainLock;
        this.ownTx = new TransactionTemplate(transactionManager);
        this.ownTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
        this.window = (window == null || window.isNegative() || window.isZero()) ? DEFAULT_WINDOW : window;
    }

    /**
     * Remembers the attempt on the current request; it is written when the request ends. Outside
     * a request nothing is recorded. Never touches the database and never throws.
     */
    @SuppressWarnings("unchecked")
    public void markAttempt(EndpointDevice device, String channel, String reason) {
        try {
            if (device == null || device.getId() == null || device.getTenantId() == null) {
                return;
            }
            RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
            if (attributes == null) {
                return;
            }
            Object current = attributes.getAttribute(PENDING_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
            List<PendingAttempt> pending = current instanceof List<?> list
                    ? (List<PendingAttempt>) list : new ArrayList<>();
            pending.add(new PendingAttempt(device.getId(), device.getTenantId(), channel, reason));
            attributes.setAttribute(PENDING_ATTRIBUTE, pending, RequestAttributes.SCOPE_REQUEST);
        } catch (RuntimeException ex) {
            log.warn("revoked agent access attempt not marked ({}): {}", reason, ex.getClass().getSimpleName());
        }
    }

    /** Whether this request marked an attempt. */
    public boolean hasPending(HttpServletRequest request) {
        return request.getAttribute(PENDING_ATTRIBUTE) instanceof List<?> list && !list.isEmpty();
    }

    /**
     * Writes the attempts this request marked. Must run when the request holds no transaction (the
     * filter calls it at the very end); if one is still active nothing is written, so a second
     * connection is never requested while the first is held. Never throws.
     */
    public void writePending(HttpServletRequest request) {
        Object current = request.getAttribute(PENDING_ATTRIBUTE);
        if (!(current instanceof List<?> pending) || pending.isEmpty()) {
            return;
        }
        request.removeAttribute(PENDING_ATTRIBUTE);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            log.warn("revoked agent access audit skipped: a transaction is still active at request end");
            return;
        }
        for (Object item : pending) {
            if (item instanceof PendingAttempt attempt) {
                write(attempt);
            }
        }
    }

    private void write(PendingAttempt attempt) {
        try {
            ownTx.executeWithoutResult(status -> {
                auditChainLock.lockTenantChain(attempt.tenantId());
                Instant since = Instant.now(clock).minus(window);
                if (auditRepository.existsByTenantIdAndDevice_IdAndEventTypeAndOccurredAtAfter(
                        attempt.tenantId(), attempt.deviceId(), EVENT_TYPE, since)) {
                    return;
                }
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("channel", attempt.channel());
                metadata.put("reason", attempt.reason());
                metadata.put("authenticated", Boolean.FALSE);
                metadata.put("windowSeconds", window.getSeconds());
                auditService.record(attempt.tenantId(), deviceRepository.getReferenceById(attempt.deviceId()), null,
                        EVENT_TYPE, ACTION, ACTOR, null, metadata, null, null);
            });
        } catch (RuntimeException ex) {
            log.warn("revoked agent access audit not written for device {} ({}): {}",
                    attempt.deviceId(), attempt.reason(), ex.getClass().getSimpleName());
        }
    }
}
