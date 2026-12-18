package com.example.endpointadmin.controller;

import com.example.endpointadmin.config.ConditionalOnPrimaryEndpointPlane;
import com.example.endpointadmin.dto.v1.agent.ConsumeMaintenanceTokenRequest;
import com.example.endpointadmin.dto.v1.agent.ConsumeMaintenanceTokenResponse;
import com.example.endpointadmin.security.DeviceCredentialResult;
import com.example.endpointadmin.service.EndpointMaintenanceTokenService;
import com.example.endpointadmin.service.MachineCertAutoEnrollService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.UUID;

/**
 * BE-013 — maintenance-token consume for machine-certificate (mTLS) agents.
 *
 * <p>Mirrors {@code POST /api/v1/agent/maintenance-tokens/consume} (HMAC), but authenticates the
 * device by the presented machine certificate, exactly like the other mTLS agent endpoints
 * (passthrough fixed tenant; forwarded certificate header only when explicitly enabled), and then
 * calls the same {@link EndpointMaintenanceTokenService#consumeToken}: device binding, single use
 * under a row lock, expiry and the deny audits stay single-sourced there.
 *
 * <p>In addition, because consuming a maintenance token authorises stopping or uninstalling the
 * agent, the presented certificate must be the enrolled one: its SHA-256 thumbprint must equal the
 * active certificate's. A different certificate with the same SAN is refused (401) before the
 * token is looked at.
 */
@RestController
@RequestMapping("/api/v1/endpoint-agent/maintenance-tokens")
@ConditionalOnPrimaryEndpointPlane
public class AgentMachineCertMaintenanceTokenController {

    private static final Logger log = LoggerFactory.getLogger(AgentMachineCertMaintenanceTokenController.class);

    private final MachineCertAutoEnrollService certService;
    private final EndpointMaintenanceTokenService maintenanceTokenService;
    private final boolean forwardHeaderEnabled;
    private final boolean passthroughEnabled;
    private final int passthroughPort;
    private final String passthroughFixedTenantId;

    public AgentMachineCertMaintenanceTokenController(
            MachineCertAutoEnrollService certService,
            EndpointMaintenanceTokenService maintenanceTokenService,
            @Value("${endpoint-admin.mtls.forward-header.enabled:false}") boolean forwardHeaderEnabled,
            @Value("${endpoint-admin.mtls.passthrough.enabled:false}") boolean passthroughEnabled,
            @Value("${endpoint-admin.mtls.passthrough.port:8443}") int passthroughPort,
            @Value("${endpoint-admin.mtls.passthrough.fixed-tenant-id:}") String passthroughFixedTenantId) {
        this.certService = certService;
        this.maintenanceTokenService = maintenanceTokenService;
        this.forwardHeaderEnabled = forwardHeaderEnabled;
        this.passthroughEnabled = passthroughEnabled;
        this.passthroughPort = passthroughPort;
        this.passthroughFixedTenantId = passthroughFixedTenantId;
    }

    @PostMapping("/consume")
    public ResponseEntity<ConsumeMaintenanceTokenResponse> consume(HttpServletRequest servletRequest,
                                                                   @Valid @RequestBody ConsumeMaintenanceTokenRequest request) {
        X509Certificate cert = resolveClientCert(servletRequest);
        UUID tenantId = resolveTenantId(servletRequest);
        // One certificate record supplies the device, the tenant and the thumbprint check.
        DeviceCredentialResult principal = certService.authenticateLifecycleWithCurrentCertificate(cert, tenantId);
        return ResponseEntity.accepted().body(maintenanceTokenService.consumeToken(principal, request));
    }

    private X509Certificate resolveClientCert(HttpServletRequest request) {
        Object attr = request.getAttribute(AgentMachineCertEnrollmentController.CERT_REQUEST_ATTRIBUTE);
        if (attr instanceof X509Certificate[] arr && arr.length > 0) {
            return arr[0];
        }
        if (attr instanceof X509Certificate single) {
            return single;
        }
        if (forwardHeaderEnabled) {
            String pemHeader = request.getHeader(AgentMachineCertEnrollmentController.CERT_FORWARD_HEADER);
            if (pemHeader != null && !pemHeader.isBlank()) {
                return parseForwardedPem(pemHeader);
            }
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "MTLS_CERT_MISSING");
    }

    private X509Certificate parseForwardedPem(String pemHeader) {
        try {
            String pem = URLDecoder.decode(pemHeader, StandardCharsets.UTF_8);
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            try (ByteArrayInputStream in = new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8))) {
                return (X509Certificate) cf.generateCertificate(in);
            }
        } catch (CertificateException | java.io.IOException ex) {
            log.warn("Failed to parse forwarded X-Client-Cert header for maintenance-token consume.");
            log.debug("Forwarded X-Client-Cert parse failure detail", ex);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "MTLS_CERT_FORWARD_INVALID");
        }
    }

    private UUID resolveTenantId(HttpServletRequest request) {
        if (passthroughEnabled && request.getLocalPort() == passthroughPort) {
            return UUID.fromString(passthroughFixedTenantId.trim());
        }
        String header = request.getHeader(AgentMachineCertEnrollmentController.TENANT_HEADER);
        if (header == null || header.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "TENANT_HEADER_REQUIRED");
        }
        try {
            return UUID.fromString(header.trim());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "TENANT_HEADER_INVALID");
        }
    }
}
