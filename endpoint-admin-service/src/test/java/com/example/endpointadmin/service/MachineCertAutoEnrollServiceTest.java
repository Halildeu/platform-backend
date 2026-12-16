package com.example.endpointadmin.service;

import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.dto.v1.agent.AutoEnrollmentRequest;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.repository.EndpointAuditEventRepository;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointMachineCertRepository;
import com.example.endpointadmin.security.MachineCertExtractor;
import com.example.endpointadmin.security.TestX509Certs;
import com.example.endpointadmin.testsupport.IsolatedH2DataJpaTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Faz 22.3 — H2 {@link IsolatedH2DataJpaTest} slice for the auto-enroll
 * service. Covers idempotency + fingerprint dedupe + cross-tenant boundary
 * without needing a real Postgres (partial unique index behaviors are
 * exercised in the Postgres integration test).
 *
 * <p>Note on @Import set: matches the @Import set of
 * {@link com.example.endpointadmin.service.EndpointEnrollmentServiceTest}
 * (plus {@link MachineCertAutoEnrollService}). Spring's test-context cache
 * key includes the @Import set; aligning the sets lets the two suites
 * share one cached context instead of booting two — a pure boot-time
 * optimization. Cross-class schema isolation no longer depends on this
 * alignment: each distinct Spring context boot under
 * {@code @IsolatedH2DataJpaTest} gets its own UUID-named H2 instance, and
 * classes whose merged context configurations are identical safely share
 * that same URL (no teardown happens between cache-sharing classes). A
 * sibling's {@code create-drop} cycle can therefore never drop this
 * class's tables (see
 * {@link com.example.endpointadmin.testsupport.IsolatedH2DataJpaTest}).
 */
@IsolatedH2DataJpaTest
@Import({
        TimeConfig.class,
        EndpointEnrollmentService.class,
        EndpointDeviceService.class,
        DeviceCredentialService.class,
        EndpointAuditService.class,
        com.example.endpointadmin.audit.NoOpAuditChainLock.class,
        com.example.endpointadmin.security.EnrollmentTokenGenerator.class,
        com.example.endpointadmin.security.EnrollmentTokenHasher.class,
        com.example.endpointadmin.security.EnrollmentAttemptLimiter.class,
        com.example.endpointadmin.security.DeviceSecretGenerator.class,
        com.example.endpointadmin.security.AesGcmDeviceSecretProtector.class,
        MachineCertAutoEnrollService.class
})
class MachineCertAutoEnrollServiceTest {

    private static final UUID TENANT_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID TENANT_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

    @Autowired
    private MachineCertAutoEnrollService service;

    @Autowired
    private EndpointMachineCertRepository certRepository;

    @Autowired
    private EndpointDeviceRepository deviceRepository;

    @Autowired
    private EndpointAuditEventRepository auditRepository;

    private static AutoEnrollmentRequest sampleRequest(String fingerprint) {
        return new AutoEnrollmentRequest(
                fingerprint,
                "DESKTOP-TEST",
                "windows",
                "10.0.26200",
                "26200",
                "acik.local",
                "amd64",
                "0.1.0",
                1
        );
    }

    @Test
    void firstEnrollmentReturns201AndCreatesActiveCertRow() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(guid);

        var outcome = service.autoEnroll(cert, TENANT_A, sampleRequest("fp-001"));

        assertThat(outcome.status()).isEqualTo(HttpStatus.CREATED);
        assertThat(outcome.body().status()).isEqualTo("enrolled");
        assertThat(outcome.body().deviceId()).isNotNull();
        assertThat(outcome.body().certInfo().sanUri())
                .isEqualTo("adcomputer:" + guid.toString().toLowerCase());

        var active = certRepository.findActiveBySanUri(outcome.body().certInfo().sanUri());
        assertThat(active).isPresent();
        assertThat(active.get().getTenantId()).isEqualTo(TENANT_A);
        assertThat(active.get().getMachineFingerprint()).isEqualTo("fp-001");
    }

    @Test
    void secondEnrollmentWithSameCertReturns200AlreadyEnrolled() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(guid);

        var first = service.autoEnroll(cert, TENANT_A, sampleRequest("fp-idem"));
        String sanUri = first.body().certInfo().sanUri();
        var firstActive = certRepository.findActiveBySanUri(sanUri).orElseThrow();
        var second = service.autoEnroll(cert, TENANT_A, sampleRequest("fp-idem"));

        assertThat(first.status()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.status()).isEqualTo(HttpStatus.OK);
        assertThat(second.body().status()).isEqualTo("already-enrolled");
        assertThat(second.body().deviceId()).isEqualTo(first.body().deviceId());

        var stillActive = certRepository.findActiveBySanUri(sanUri).orElseThrow();
        assertThat(stillActive.getId()).isEqualTo(firstActive.getId());
        assertThat(certRepository.findAll().stream()
                .filter(c -> sanUri.equals(c.getSanUri()))
                .filter(c -> c.getRevokedAt() != null)
                .count()).isZero();
    }

    @Test
    void lifecycleAuthenticationReturnsDeviceCredentialForActiveMachineCert() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(guid);
        var enrolled = service.autoEnroll(cert, TENANT_A, sampleRequest("fp-life"));

        var principal = service.authenticateLifecycle(cert, TENANT_A);

        assertThat(principal.deviceId()).isEqualTo(enrolled.body().deviceId().toString());
        assertThat(principal.credentialId()).startsWith("machine-cert:");
        assertThat(principal.authenticatedAt()).isNotNull();
    }

    @Test
    void lifecycleAuthenticationRejectsCrossTenantMachineCert() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(guid);
        service.autoEnroll(cert, TENANT_A, sampleRequest("fp-life-x"));

        assertThatThrownBy(() -> service.authenticateLifecycle(cert, TENANT_B))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                        .isEqualTo(HttpStatus.FORBIDDEN))
                .hasMessageContaining("TENANT_BOUNDARY");
    }

    @Test
    void lifecycleAuthenticationRejectsACertBoundToAnotherTenantsDevice() {
        // gitops#2802 F3: device_id is a single-column FK, so a corrupt/raced row can pair a tenant-A cert
        // with a tenant-B device. The request tenant matches the cert, but the bound device must too.
        X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());
        var enrolled = service.autoEnroll(cert, TENANT_A, sampleRequest("fp-life-bound"));
        var device = deviceRepository.findById(enrolled.body().deviceId()).orElseThrow();
        device.setTenantId(TENANT_B);
        device.setOrgId(TENANT_B);
        deviceRepository.saveAndFlush(device);

        assertThatThrownBy(() -> service.authenticateLifecycle(cert, TENANT_A))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                        .isEqualTo(HttpStatus.FORBIDDEN))
                .hasMessageContaining("TENANT_BOUNDARY");
    }

    @Test
    void autoEnrollRejectsACertBoundToAnotherTenantsDevice_activeOrDecommissioned_alike() {
        // gitops#2802 F3: the already-enrolled branch of autoEnroll must apply the same device-tenant check
        // as authenticateLifecycle, before revealing the device's state or id: one 403 for both states.
        for (DeviceStatus bound : new DeviceStatus[]{DeviceStatus.ONLINE, DeviceStatus.DECOMMISSIONED}) {
            X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());
            var enrolled = service.autoEnroll(cert, TENANT_A, sampleRequest("fp-auto-bound-" + bound));
            var device = deviceRepository.findById(enrolled.body().deviceId()).orElseThrow();
            device.setTenantId(TENANT_B);
            device.setOrgId(TENANT_B);
            device.setHostname("DESKTOP-BOUND-" + bound);   // keep (tenant, hostname) unique across iterations
            device.setStatus(bound);
            deviceRepository.saveAndFlush(device);

            assertThatThrownBy(() -> service.autoEnroll(cert, TENANT_A, sampleRequest("fp-auto-bound-" + bound)))
                    .as("bound device %s", bound)
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                            .isEqualTo(HttpStatus.FORBIDDEN))
                    .hasMessageContaining("TENANT_BOUNDARY");
        }
    }

    @Test
    void lifecycleAuthenticationRejectsUnenrolledMachineCert() {
        X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());

        assertThatThrownBy(() -> service.authenticateLifecycle(cert, TENANT_A))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                        .isEqualTo(HttpStatus.UNAUTHORIZED))
                .hasMessageContaining("MACHINE_CERT_NOT_ENROLLED");
    }

    @Test
    void lifecycleAuthenticationRejectsDecommissionedDevice() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(guid);
        var enrolled = service.autoEnroll(cert, TENANT_A, sampleRequest("fp-life-decom"));

        var device = deviceRepository.findById(enrolled.body().deviceId()).orElseThrow();
        device.setStatus(DeviceStatus.DECOMMISSIONED);
        deviceRepository.saveAndFlush(device);

        assertThatThrownBy(() -> service.authenticateLifecycle(cert, TENANT_A))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                        .isEqualTo(HttpStatus.CONFLICT))
                .satisfies(e -> assertThat(((ResponseStatusException) e).getReason())
                        .containsIgnoringCase("decommission"));
    }

    @Test
    void reenrollmentWithSameSanAndNewCertRotatesActiveCertRow() {
        UUID guid = UUID.randomUUID();
        X509Certificate firstCert = TestX509Certs.builder()
                .objectGuid(guid)
                .clientAuth(true)
                .validForDays(30)
                .build();
        X509Certificate renewedCert = TestX509Certs.builder()
                .objectGuid(guid)
                .clientAuth(true)
                .validForDays(60)
                .build();

        var first = service.autoEnroll(firstCert, TENANT_A, sampleRequest("fp-rotate"));
        String sanUri = first.body().certInfo().sanUri();
        var firstActive = certRepository.findActiveBySanUri(sanUri).orElseThrow();
        String firstThumbprint = firstActive.getCertThumbprint();
        var renewedParsed = MachineCertExtractor.extract(renewedCert, Instant.now());

        var second = service.autoEnroll(renewedCert, TENANT_A, sampleRequest("fp-rotate"));

        assertThat(second.status()).isEqualTo(HttpStatus.OK);
        assertThat(second.body().status()).isEqualTo("already-enrolled");
        assertThat(second.body().deviceId()).isEqualTo(first.body().deviceId());
        assertThat(second.body().certInfo().thumbprint()).isEqualTo(renewedParsed.thumbprint());

        var rotatedActive = certRepository.findActiveBySanUri(sanUri).orElseThrow();
        assertThat(rotatedActive.getId()).isNotEqualTo(firstActive.getId());
        assertThat(rotatedActive.getCertThumbprint()).isEqualTo(renewedParsed.thumbprint());
        assertThat(rotatedActive.getCertSerial()).isEqualTo(renewedParsed.serial());
        assertThat(rotatedActive.getRevokedAt()).isNull();

        var revokedPrevious = certRepository.findById(firstActive.getId()).orElseThrow();
        assertThat(revokedPrevious.getCertThumbprint()).isEqualTo(firstThumbprint);
        assertThat(revokedPrevious.getRevokedAt()).isNotNull();
        assertThat(revokedPrevious.getRevokedReason()).isEqualTo("CERT_ROTATED");

        long rotatedAuditEvents = auditRepository.findAll().stream()
                .filter(e -> e.getEventType().equals(MachineCertAutoEnrollService.EVENT_SUCCESS))
                .filter(e -> "cert-rotated".equals(e.getMetadata().get("outcome")))
                .count();
        assertThat(rotatedAuditEvents).isEqualTo(1);
    }

    @Test
    void reenrollmentWithSameSanAndConflictingFingerprintReturns409() {
        UUID guid1 = UUID.randomUUID();
        UUID guid2 = UUID.randomUUID();
        X509Certificate firstCert = TestX509Certs.builder()
                .objectGuid(guid1)
                .clientAuth(true)
                .validForDays(30)
                .build();
        X509Certificate renewedCert = TestX509Certs.builder()
                .objectGuid(guid1)
                .clientAuth(true)
                .validForDays(60)
                .build();
        X509Certificate otherCert = TestX509Certs.validClientCert(guid2);

        var first = service.autoEnroll(firstCert, TENANT_A, sampleRequest("fp-rotate-original"));
        service.autoEnroll(otherCert, TENANT_A, sampleRequest("fp-other-active"));
        String sanUri = first.body().certInfo().sanUri();
        var originalActive = certRepository.findActiveBySanUri(sanUri).orElseThrow();

        assertThatThrownBy(() ->
                service.autoEnroll(renewedCert, TENANT_A, sampleRequest("fp-other-active")))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                        .isEqualTo(HttpStatus.CONFLICT))
                .hasMessageContaining("FINGERPRINT_CONFLICT");

        var stillActive = certRepository.findActiveBySanUri(sanUri).orElseThrow();
        assertThat(stillActive.getId()).isEqualTo(originalActive.getId());
        assertThat(stillActive.getCertThumbprint()).isEqualTo(originalActive.getCertThumbprint());
        assertThat(stillActive.getRevokedAt()).isNull();

        long failed = auditRepository.findAll().stream()
                .filter(e -> e.getEventType().equals(MachineCertAutoEnrollService.EVENT_FAILED))
                .filter(e -> e.getTenantId().equals(TENANT_A))
                .filter(e -> "FINGERPRINT_CONFLICT".equals(e.getMetadata().get("reason")))
                .count();
        assertThat(failed)
                .as("same-SAN rotation must preserve fingerprint conflict fail-close")
                .isEqualTo(1);
    }

    /**
     * Codex 019ea789 iter-2 regression — the already-enrolled active-cert path
     * must FAIL-CLOSE with 409 on a DECOMMISSIONED device, not silently return
     * 200 already-enrolled (which would let a decommissioned machine keep
     * re-presenting its cert and re-adopting itself). Only an admin reactivate
     * restores enrollment.
     */
    @Test
    void reenrollmentOfDecommissionedDeviceReturns409() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(guid);
        var first = service.autoEnroll(cert, TENANT_A, sampleRequest("fp-decom"));

        var device = deviceRepository.findById(first.body().deviceId()).orElseThrow();
        device.setStatus(DeviceStatus.DECOMMISSIONED);
        deviceRepository.saveAndFlush(device);

        assertThatThrownBy(() -> service.autoEnroll(cert, TENANT_A, sampleRequest("fp-decom")))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                        .isEqualTo(HttpStatus.CONFLICT))
                .satisfies(e -> assertThat(((ResponseStatusException) e).getReason())
                        .containsIgnoringCase("decommission"));
    }

    @Test
    void crossTenantPresentationReturns403() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(guid);

        service.autoEnroll(cert, TENANT_A, sampleRequest("fp-x"));

        assertThatThrownBy(() -> service.autoEnroll(cert, TENANT_B, sampleRequest("fp-x")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("TENANT_BOUNDARY");
    }

    @Test
    void distinctActiveCertWithSameFingerprintReturns409() {
        UUID guid1 = UUID.randomUUID();
        UUID guid2 = UUID.randomUUID();
        X509Certificate cert1 = TestX509Certs.validClientCert(guid1);
        X509Certificate cert2 = TestX509Certs.validClientCert(guid2);

        service.autoEnroll(cert1, TENANT_A, sampleRequest("fp-clone"));

        assertThatThrownBy(() ->
                service.autoEnroll(cert2, TENANT_A, sampleRequest("fp-clone")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("FINGERPRINT_CONFLICT");
    }

    @Test
    void expiredCertReturns401() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.builder()
                .objectGuid(guid)
                .expiredDaysAgo(1)
                .build();

        assertThatThrownBy(() ->
                service.autoEnroll(cert, TENANT_A, sampleRequest("fp-exp")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("CERT_EXPIRED");
    }

    @Test
    void missingClientAuthEkuReturns401() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.builder()
                .objectGuid(guid)
                .clientAuth(false)
                .validForDays(30)
                .build();

        assertThatThrownBy(() ->
                service.autoEnroll(cert, TENANT_A, sampleRequest("fp-noeku")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("CERT_EKU_MISSING_CLIENT_AUTH");
    }

    @Test
    void missingSanUriReturns401() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.builder()
                .objectGuid(guid)
                .includeSanUri(false)
                .validForDays(30)
                .build();

        assertThatThrownBy(() ->
                service.autoEnroll(cert, TENANT_A, sampleRequest("fp-nosan")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("CERT_SAN_URI_MISSING");
    }

    @Test
    void deviceIsCreatedOnFirstEnroll() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(guid);

        var outcome = service.autoEnroll(cert, TENANT_A, sampleRequest("fp-dev"));

        var device = deviceRepository.findById(outcome.body().deviceId());
        assertThat(device).isPresent();
        assertThat(device.get().getTenantId()).isEqualTo(TENANT_A);
        assertThat(device.get().getHostname()).isEqualTo("DESKTOP-TEST");
        assertThat(device.get().getMachineFingerprint()).isEqualTo("fp-dev");
        assertThat(device.get().getDomainName()).isEqualTo("acik.local");
    }

    /**
     * Codex 019e6dc9 P0-2 absorb: the failure-path audit row must SURVIVE
     * the {@code ResponseStatusException} that the service throws. Without
     * {@code noRollbackFor = ResponseStatusException.class} on the outer
     * {@code @Transactional} the row would roll back and forensic evidence
     * of a refused enrollment would be lost.
     */
    @Test
    void expiredCertEmitsFailedAuditEvent() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.builder()
                .objectGuid(guid)
                .expiredDaysAgo(1)
                .build();

        assertThatThrownBy(() ->
                service.autoEnroll(cert, TENANT_A, sampleRequest("fp-audit-exp")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("CERT_EXPIRED");

        long failed = auditRepository.findAll().stream()
                .filter(e -> e.getEventType().equals(MachineCertAutoEnrollService.EVENT_FAILED))
                .filter(e -> e.getTenantId().equals(TENANT_A))
                .filter(e -> {
                    Object reason = e.getMetadata().get("reason");
                    return "CERT_EXPIRED".equals(reason);
                })
                .count();
        assertThat(failed)
                .as("CERT_EXPIRED failure must persist a MACHINE_CERT_AUTO_ENROLL_FAILED row")
                .isEqualTo(1);
    }

    @Test
    void fingerprintConflictEmitsFailedAuditEvent() {
        UUID guid1 = UUID.randomUUID();
        UUID guid2 = UUID.randomUUID();
        X509Certificate cert1 = TestX509Certs.validClientCert(guid1);
        X509Certificate cert2 = TestX509Certs.validClientCert(guid2);

        service.autoEnroll(cert1, TENANT_A, sampleRequest("fp-audit-clone"));

        assertThatThrownBy(() ->
                service.autoEnroll(cert2, TENANT_A, sampleRequest("fp-audit-clone")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("FINGERPRINT_CONFLICT");

        long failed = auditRepository.findAll().stream()
                .filter(e -> e.getEventType().equals(MachineCertAutoEnrollService.EVENT_FAILED))
                .filter(e -> e.getTenantId().equals(TENANT_A))
                .filter(e -> "FINGERPRINT_CONFLICT".equals(e.getMetadata().get("reason")))
                .count();
        assertThat(failed)
                .as("FINGERPRINT_CONFLICT failure must persist a FAILED audit row")
                .isEqualTo(1);
    }

    @Test
    void fingerprintConflictAuditNeverNamesAnotherTenantsDevice() {
        // gitops#2802 tenant boundary: an active tenant-A cert whose bound device moved to tenant B must not
        // leak that device's id into tenant A's FINGERPRINT_CONFLICT audit; the conflict is still refused.
        var foreign = service.autoEnroll(TestX509Certs.validClientCert(UUID.randomUUID()), TENANT_A,
                sampleRequest("fp-audit-foreign"));
        var device = deviceRepository.findById(foreign.body().deviceId()).orElseThrow();
        device.setTenantId(TENANT_B);
        device.setOrgId(TENANT_B);
        device.setHostname("DESKTOP-FOREIGN");
        deviceRepository.saveAndFlush(device);

        assertThatThrownBy(() -> service.autoEnroll(TestX509Certs.validClientCert(UUID.randomUUID()), TENANT_A,
                sampleRequest("fp-audit-foreign")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("FINGERPRINT_CONFLICT");

        var conflictAudits = auditRepository.findAll().stream()
                .filter(e -> e.getEventType().equals(MachineCertAutoEnrollService.EVENT_FAILED))
                .filter(e -> e.getTenantId().equals(TENANT_A))
                .filter(e -> "FINGERPRINT_CONFLICT".equals(e.getMetadata().get("reason")))
                .toList();
        assertThat(conflictAudits).hasSize(1);
        assertThat(String.valueOf(conflictAudits.get(0).getMetadata()))
                .doesNotContain(foreign.body().deviceId().toString());
    }

    @Test
    void crossTenantPresentationEmitsFailedAuditEvent() {
        UUID guid = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(guid);

        service.autoEnroll(cert, TENANT_A, sampleRequest("fp-audit-cross"));

        assertThatThrownBy(() ->
                service.autoEnroll(cert, TENANT_B, sampleRequest("fp-audit-cross")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("TENANT_BOUNDARY");

        long failed = auditRepository.findAll().stream()
                .filter(e -> e.getEventType().equals(MachineCertAutoEnrollService.EVENT_FAILED))
                .filter(e -> e.getTenantId().equals(TENANT_B))
                .filter(e -> "TENANT_BOUNDARY".equals(e.getMetadata().get("reason")))
                .count();
        assertThat(failed)
                .as("TENANT_BOUNDARY failure must persist a FAILED audit row under requested tenant")
                .isEqualTo(1);
    }
}
