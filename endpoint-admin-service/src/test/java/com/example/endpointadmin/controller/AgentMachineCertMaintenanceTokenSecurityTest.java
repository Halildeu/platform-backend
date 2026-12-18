package com.example.endpointadmin.controller;

import com.example.commonauth.openfga.OpenFgaAuthzService;
import com.example.endpointadmin.config.MtlsSecurityConfig;
import com.example.endpointadmin.repository.EndpointMachineCertRepository;
import com.example.endpointadmin.service.EndpointMaintenanceTokenService;
import com.example.endpointadmin.service.MachineCertAutoEnrollService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * BE-013 — the non-local mTLS chain lets the machine-certificate consume request reach the
 * controller (which then requires a client certificate: 401), instead of the denyAll fallback
 * (403); other methods on the path stay closed.
 */
@WebMvcTest(AgentMachineCertMaintenanceTokenController.class)
@ActiveProfiles("test")
@Import(MtlsSecurityConfig.class)
@TestPropertySource(properties = {
        "endpoint-admin.mtls.forward-header.enabled=false",
        "endpoint-admin.mtls.passthrough.enabled=true",
        "endpoint-admin.mtls.passthrough.port=8443",
        "endpoint-admin.mtls.passthrough.fixed-tenant-id=aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
})
class AgentMachineCertMaintenanceTokenSecurityTest {

    private static final String PATH = "/api/v1/endpoint-agent/maintenance-tokens/consume";
    private static final String BODY = "{\"maintenanceToken\":\"plain-maintenance-token\",\"agentVersion\":\"0.3.0\"}";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private MachineCertAutoEnrollService certService;

    @MockitoBean
    private EndpointMaintenanceTokenService maintenanceTokenService;

    @MockitoBean
    private EndpointMachineCertRepository certRepository;

    @MockitoBean
    private OpenFgaAuthzService authzService;

    @Test
    void consumeWithoutAClientCertificateIsUnauthorized_notDeniedByTheChain() throws Exception {
        mockMvc.perform(post(PATH).contentType("application/json").content(BODY))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(certService, maintenanceTokenService);
    }

    @Test
    void otherMethodsOnThePathStayClosed() throws Exception {
        mockMvc.perform(get(PATH)).andExpect(status().isForbidden());
        mockMvc.perform(put(PATH).contentType("application/json").content(BODY)).andExpect(status().isForbidden());
        mockMvc.perform(delete(PATH)).andExpect(status().isForbidden());
        verifyNoInteractions(certService, maintenanceTokenService);
    }
}
