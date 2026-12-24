package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.AuditIntegrityVerifier;
import com.example.endpointadmin.audit.CommandReceiptEvidence;
import com.example.endpointadmin.audit.PgAdvisoryAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResponse;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResultRequest;
import com.example.endpointadmin.model.CommandResultStatus;
import com.example.endpointadmin.model.CommandStatus;
import com.example.endpointadmin.model.CommandType;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointCommand;
import com.example.endpointadmin.model.EndpointCommandResult;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.model.OsType;
import com.example.endpointadmin.repository.EndpointCommandRepository;
import com.example.endpointadmin.repository.EndpointCommandResultRepository;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.security.AesGcmDeviceSecretProtector;
import com.example.endpointadmin.security.DeviceCredentialResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AUDIT-002 on real PostgreSQL, each call in its own committed transaction: the
 * events survive the append-only trigger, the chain verifies, and the digest of
 * a result read back from jsonb is the one in the chain.
 */
@Testcontainers
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
        TimeConfig.class,
        PgAdvisoryAuditChainLock.class,
        AuditIntegrityVerifier.class,
        EndpointAgentCommandService.class,
        EndpointAgentCommandMetrics.class,
        EndpointAuditService.class,
        EndpointSoftwareInventoryService.class,
        com.example.endpointadmin.security.SoftwareInventoryPayloadPolicy.class,
        com.example.endpointadmin.security.WinGetEgressPayloadPolicy.class,
        com.example.endpointadmin.security.InstallEvidencePayloadPolicy.class,
        EndpointInstallAuditService.class,
        com.example.endpointadmin.security.HardwareInventoryPayloadPolicy.class,
        EndpointHardwareInventoryService.class,
        com.example.endpointadmin.security.DeviceHealthPayloadPolicy.class,
        EndpointDeviceHealthService.class,
        com.example.endpointadmin.security.OutdatedSoftwarePayloadPolicy.class,
        EndpointOutdatedSoftwareService.class,
        com.example.endpointadmin.security.HotfixPosturePayloadPolicy.class,
        EndpointHotfixPostureService.class,
        com.example.endpointadmin.security.DiagnosticsPayloadPolicy.class,
        EndpointDiagnosticsService.class,
        com.example.endpointadmin.security.ServicesPayloadPolicy.class,
        EndpointServicesService.class,
        com.example.endpointadmin.security.StartupExposurePayloadPolicy.class,
        EndpointStartupExposureService.class,
        com.example.endpointadmin.security.AppControlPayloadPolicy.class,
        EndpointAppControlService.class,
        com.example.endpointadmin.security.SecurityNetworkPayloadPolicy.class,
        com.example.endpointadmin.security.BackupDryRunManifestPayloadPolicy.class,
        com.example.endpointadmin.security.UninstallEvidencePayloadPolicy.class,
        EndpointUninstallAuditService.class,
        EndpointCommandSecretService.class,
        AesGcmDeviceSecretProtector.class
})
class CommandReceiptAuditPostgresIntegrationTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("endpoint_admin")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.default-schema", () -> "public");
        registry.add("spring.flyway.schemas", () -> "public");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "public");
        registry.add("endpoint-admin.secrets.encryption-key", () -> "test-endpoint-command-secret-key");
    }

    private static final UUID TENANT = UUID.fromString("bbbbbbbb-0002-0002-0002-bbbbbbbbbbbb");

    @Autowired
    private EndpointAgentCommandService service;
    @Autowired
    private EndpointDeviceRepository deviceRepository;
    @Autowired
    private EndpointCommandRepository commandRepository;
    @Autowired
    private EndpointCommandResultRepository resultRepository;
    @Autowired
    private AuditIntegrityVerifier verifier;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void theStoredResultMatchesTheDigestInAVerifiedChain() {
        EndpointDevice device = device();
        EndpointCommand command = command(device, CommandType.LOCK_USER_LOGIN);
        AgentCommandResponse claim = service.claimNext(principal(device)).orElseThrow();
        service.submitResult(principal(device), command.getId(), new AgentCommandResultRequest(
                claim.claimId(), 1, CommandResultStatus.PARTIAL, "özet",
                Map.of("z", 1, "large", 1.0E7, "huge", 1.0E20, "small", 0.000001, "list", List.of(1.50, "a", true)),
                "CODE", "message", 3, Instant.parse("2026-12-24T07:00:00.123456789Z"), Instant.now()));

        assertThat(verifier.verifyTenant(TENANT).valid()).isTrue();
        assertThat(eventTypes(command)).containsExactly(
                "ENDPOINT_COMMAND_CLAIM_ISSUED", "ENDPOINT_COMMAND_RESULT_RECORDED");
        EndpointCommandResult stored = resultRepository.findByCommand_Id(command.getId()).orElseThrow();
        assertThat(CommandReceiptEvidence.resultSha256(stored)).isEqualTo(chainedDigest(command));

        jdbc.update("UPDATE endpoint_command_results SET result_payload = "
                + "jsonb_set(result_payload, '{details,z}', '2') WHERE command_id = ?", command.getId());
        stored = resultRepository.findByCommand_Id(command.getId()).orElseThrow();
        assertThat(CommandReceiptEvidence.resultSha256(stored)).isNotEqualTo(chainedDigest(command));
    }

    @Test
    void devicesClaimingAtTheSameTimeLeaveOneValidChain() throws Exception {
        List<EndpointCommand> commands = new ArrayList<>();
        List<Callable<Boolean>> polls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            EndpointDevice device = device();
            commands.add(command(device, CommandType.LOCK_USER_LOGIN));
            polls.add(() -> service.claimNext(principal(device)).isPresent());
        }
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (Future<Boolean> poll : pool.invokeAll(polls)) {
                assertThat(poll.get()).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(commands).allSatisfy(command -> assertThat(eventTypes(command)).hasSize(1));
        assertThat(verifier.verifyTenant(TENANT).valid()).isTrue();
    }

    @Test
    void aClaimThatCannotBeAuditedIsNotHandedOut() {
        EndpointDevice device = device();
        EndpointCommand command = command(device, CommandType.LOCK_USER_LOGIN);
        jdbc.execute("ALTER TABLE endpoint_audit_events ADD CONSTRAINT refuse_claims "
                + "CHECK (event_type <> 'ENDPOINT_COMMAND_CLAIM_ISSUED') NOT VALID");
        try {
            assertThatThrownBy(() -> service.claimNext(principal(device))).isNotNull();
        } finally {
            jdbc.execute("ALTER TABLE endpoint_audit_events DROP CONSTRAINT refuse_claims");
        }

        EndpointCommand unchanged = commandRepository.findById(command.getId()).orElseThrow();
        assertThat(unchanged.getStatus()).isEqualTo(CommandStatus.QUEUED);
        assertThat(unchanged.getAttemptCount()).isZero();
        assertThat(eventTypes(command)).isEmpty();
        assertThat(service.claimNext(principal(device))).isPresent();
    }

    private List<String> eventTypes(EndpointCommand command) {
        return jdbc.queryForList("SELECT event_type FROM endpoint_audit_events WHERE command_id = ? "
                + "ORDER BY occurred_at", String.class, command.getId());
    }

    private String chainedDigest(EndpointCommand command) {
        return jdbc.queryForObject("SELECT metadata ->> 'resultSha256' FROM endpoint_audit_events "
                + "WHERE command_id = ? AND event_type = 'ENDPOINT_COMMAND_RESULT_RECORDED'",
                String.class, command.getId());
    }

    private DeviceCredentialResult principal(EndpointDevice device) {
        return new DeviceCredentialResult(device.getId().toString(), UUID.randomUUID().toString(), Instant.now());
    }

    private EndpointDevice device() {
        EndpointDevice device = new EndpointDevice();
        device.setTenantId(TENANT);
        device.setHostname("PC-" + UUID.randomUUID());
        device.setOsType(OsType.WINDOWS);
        device.setOsVersion("Windows 11");
        device.setAgentVersion("0.2.0");
        device.setMachineFingerprint("fp-" + UUID.randomUUID());
        device.setDomainName("corp.local");
        device.setStatus(DeviceStatus.ONLINE);
        device.setLastSeenAt(Instant.now());
        return deviceRepository.saveAndFlush(device);
    }

    private EndpointCommand command(EndpointDevice device, CommandType type) {
        EndpointCommand command = new EndpointCommand();
        command.setTenantId(TENANT);
        command.setDevice(device);
        command.setCommandType(type);
        command.setIdempotencyKey("key-" + UUID.randomUUID());
        command.setStatus(CommandStatus.QUEUED);
        command.setPayload(Map.of("reason", "test",
                "catalogItemId", "7zip-stable", "packageId", "7zip.7zip", "provider", "WINGET",
                "catalogItemUuid", UUID.randomUUID().toString(),
                "catalogPackageId", "7zip.7zip", "catalogRowVersion", 1,
                "preflightDecision", "PASS", "preflightDecisionAt", Instant.now().toString()));
        command.setPriority(10);
        command.setAttemptCount(0);
        command.setMaxAttempts(3);
        command.setIssuedBySubject("requesting-admin");
        command.setVisibleAfterAt(Instant.now().minusSeconds(60));
        command.setIssuedAt(Instant.now().minusSeconds(120));
        return commandRepository.saveAndFlush(command);
    }
}
