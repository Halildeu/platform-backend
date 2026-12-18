package com.example.endpointadmin.controller;

import com.example.endpointadmin.config.SecurityConfigLocal;
import com.example.endpointadmin.dto.v1.agent.ConsumeMaintenanceTokenResponse;
import com.example.endpointadmin.model.MaintenanceAction;
import com.example.endpointadmin.security.DeviceCredentialResult;
import com.example.endpointadmin.security.TestX509Certs;
import com.example.endpointadmin.service.EndpointMaintenanceTokenService;
import com.example.endpointadmin.service.MachineCertAutoEnrollService;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * BE-013 — machine-certificate maintenance-token consume: same authentication model as the other
 * mTLS agent endpoints (passthrough fixed tenant, forwarded header only when enabled) and the same
 * consume service as the HMAC endpoint.
 */
@WebMvcTest(AgentMachineCertMaintenanceTokenController.class)
@ActiveProfiles("local")
@Import(SecurityConfigLocal.class)
@TestPropertySource(properties = {
        "endpoint-admin.mtls.forward-header.enabled=false",
        "endpoint-admin.mtls.passthrough.enabled=true",
        "endpoint-admin.mtls.passthrough.port=8443",
        "endpoint-admin.mtls.passthrough.fixed-tenant-id=aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
})
class AgentMachineCertMaintenanceTokenControllerTest {

    private static final String PATH = "/api/v1/endpoint-agent/maintenance-tokens/consume";
    private static final String BODY = "{\"maintenanceToken\":\"plain-maintenance-token\",\"agentVersion\":\"0.3.0\"}";
    private static final UUID FIXED_TENANT = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID DEVICE_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private MachineCertAutoEnrollService certService;

    @MockitoBean
    private EndpointMaintenanceTokenService maintenanceTokenService;

    private static RequestPostProcessor mtls(X509Certificate cert) {
        return request -> {
            request.setAttribute(AgentMachineCertEnrollmentController.CERT_REQUEST_ATTRIBUTE, new X509Certificate[]{cert});
            request.setLocalPort(8443);
            return request;
        };
    }

    private DeviceCredentialResult principal() {
        return new DeviceCredentialResult(DEVICE_ID.toString(), "machine-cert:x", Instant.now());
    }

    @Test
    void theCurrentCertificateConsumesThroughTheSharedService_withThePassthroughTenant() throws Exception {
        X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());
        DeviceCredentialResult principal = principal();
        when(certService.authenticateLifecycleWithCurrentCertificate(cert, FIXED_TENANT)).thenReturn(principal);
        when(maintenanceTokenService.consumeToken(eq(principal), any()))
                .thenReturn(new ConsumeMaintenanceTokenResponse(MaintenanceAction.UNINSTALL_AGENT, DEVICE_ID, Instant.now()));

        mockMvc.perform(post(PATH).with(mtls(cert))
                        .header("X-Tenant-Id", "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")     // ignored on the passthrough port
                        .contentType("application/json").content(BODY))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.action").value("UNINSTALL_AGENT"))
                .andExpect(jsonPath("$.deviceId").value(DEVICE_ID.toString()));

        verify(certService).authenticateLifecycleWithCurrentCertificate(cert, FIXED_TENANT);
        verify(certService, never()).authenticateLifecycle(any(), any());   // never the SAN-only check
        verify(maintenanceTokenService).consumeToken(eq(principal), any());
    }

    @Test
    void aForwardedCertificateHeaderIsNotTrustedWhenForwardingIsOff() throws Exception {
        mockMvc.perform(post(PATH)
                        .header(AgentMachineCertEnrollmentController.CERT_FORWARD_HEADER, "-----BEGIN CERTIFICATE-----x")
                        .header("X-Tenant-Id", FIXED_TENANT.toString())
                        .contentType("application/json").content(BODY))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(certService, maintenanceTokenService);
    }

    @Test
    void anotherCertificateWithTheSameSanIsNotTheCurrentOne_andCannotConsume() throws Exception {
        UUID guid = UUID.randomUUID();
        X509Certificate presented = TestX509Certs.validClientCert(guid);    // the service finds it is not the current one
        when(certService.authenticateLifecycleWithCurrentCertificate(presented, FIXED_TENANT))
                .thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "MACHINE_CERT_NOT_CURRENT"));

        mockMvc.perform(post(PATH).with(mtls(presented)).contentType("application/json").content(BODY))
                .andExpect(status().isUnauthorized());
        verify(maintenanceTokenService, never()).consumeToken(any(), any());
    }
}
