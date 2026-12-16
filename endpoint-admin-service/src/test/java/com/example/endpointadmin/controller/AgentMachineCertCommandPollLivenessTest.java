package com.example.endpointadmin.controller;

import com.example.endpointadmin.config.SecurityConfigLocal;
import com.example.endpointadmin.security.DeviceCredentialResult;
import com.example.endpointadmin.security.TestX509Certs;
import com.example.endpointadmin.service.EndpointAgentCommandService;
import com.example.endpointadmin.service.EndpointHeartbeatService;
import com.example.endpointadmin.service.MachineCertAutoEnrollService;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.Invocation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.server.ResponseStatusException;

import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * platform-k8s-gitops#2802: a machine-cert agent polls commands but never
 * POSTs a heartbeat, so its liveness froze and the staleness reconciler demoted it
 * (and claimNext only serves ONLINE devices). An authenticated poll must record the
 * device's liveness through the heartbeat/liveness service, BEFORE the claim; a
 * rejected poll (decommissioned, wrong tenant) must record nothing.
 */
@WebMvcTest(AgentMachineCertCommandController.class)
@ActiveProfiles("local")
@Import(SecurityConfigLocal.class)
@TestPropertySource(properties = {
        "endpoint-admin.mtls.forward-header.enabled=false",
        "endpoint-admin.mtls.passthrough.enabled=true",
        "endpoint-admin.mtls.passthrough.port=8443",
        "endpoint-admin.mtls.passthrough.fixed-tenant-id=aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
})
class AgentMachineCertCommandPollLivenessTest {

    private static final UUID FIXED_TENANT = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");

    @Autowired private MockMvc mockMvc;
    @MockitoBean private MachineCertAutoEnrollService certService;
    @MockitoBean private EndpointAgentCommandService commandService;
    @MockitoBean private EndpointHeartbeatService heartbeatService;

    private static RequestPostProcessor mtls(X509Certificate cert) {
        return request -> {
            request.setAttribute(AgentMachineCertEnrollmentController.CERT_REQUEST_ATTRIBUTE,
                    new X509Certificate[]{cert});
            request.setLocalPort(8443);
            return request;
        };
    }

    private static DeviceCredentialResult principal() {
        return new DeviceCredentialResult(UUID.randomUUID().toString(), "machine-cert:" + UUID.randomUUID(),
                Instant.parse("2026-12-14T10:00:00Z"));
    }

    private static Optional<Invocation> livenessCallWith(Collection<Invocation> calls, DeviceCredentialResult p) {
        return calls.stream().filter(i -> Arrays.asList(i.getArguments()).contains(p)).findFirst();
    }

    @Test
    void anAuthenticatedPollRecordsTheDevicesLivenessBeforeTheClaim() throws Exception {
        DeviceCredentialResult p = principal();
        when(certService.authenticateLifecycle(any(), eq(FIXED_TENANT))).thenReturn(p);
        when(commandService.claimNext(eq(p))).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/v1/endpoint-agent/commands/next")
                        .with(mtls(TestX509Certs.validClientCert(UUID.randomUUID()))))
                .andExpect(status().isNoContent());

        Optional<Invocation> liveness = livenessCallWith(mockingDetails(heartbeatService).getInvocations(), p);
        assertThat(liveness).as("poll must record liveness for the authenticated device").isPresent();
        Invocation claim = mockingDetails(commandService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("claimNext")).findFirst().orElseThrow();
        assertThat(liveness.get().getSequenceNumber())
                .as("liveness first, so a STALE/OFFLINE device can claim on the same poll")
                .isLessThan(claim.getSequenceNumber());
    }

    @Test
    void aDecommissionedDevicesPollRecordsNothing() throws Exception {
        when(certService.authenticateLifecycle(any(), eq(FIXED_TENANT)))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "decommissioned"));

        mockMvc.perform(get("/api/v1/endpoint-agent/commands/next")
                        .with(mtls(TestX509Certs.validClientCert(UUID.randomUUID()))))
                .andExpect(status().isConflict());

        assertThat(mockingDetails(heartbeatService).getInvocations()).isEmpty();
        assertThat(mockingDetails(commandService).getInvocations()).isEmpty();
    }

    @Test
    void aCrossTenantPollRecordsNothing() throws Exception {
        when(certService.authenticateLifecycle(any(), eq(FIXED_TENANT)))
                .thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "TENANT_BOUNDARY"));

        mockMvc.perform(get("/api/v1/endpoint-agent/commands/next")
                        .with(mtls(TestX509Certs.validClientCert(UUID.randomUUID()))))
                .andExpect(status().isForbidden());

        assertThat(mockingDetails(heartbeatService).getInvocations()).isEmpty();
        assertThat(mockingDetails(commandService).getInvocations()).isEmpty();
    }

    @Test
    void submittingAResultDoesNotTouchLiveness() throws Exception {
        // Scope: only the poll cadence refreshes liveness (gitops#2802); result
        // submission keeps its existing behaviour.
        DeviceCredentialResult p = principal();
        when(certService.authenticateLifecycle(any(), eq(FIXED_TENANT))).thenReturn(p);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/endpoint-agent/commands/" + UUID.randomUUID() + "/result")
                        .contentType("application/json")
                        .content("{\"status\":\"SUCCEEDED\",\"claimId\":\"c\"}")
                        .with(mtls(TestX509Certs.validClientCert(UUID.randomUUID()))));

        assertThat(mockingDetails(heartbeatService).getInvocations()).isEmpty();
    }
}
