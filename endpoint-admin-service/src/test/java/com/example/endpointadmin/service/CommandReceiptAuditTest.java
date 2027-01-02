package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.CommandReceiptEvidence;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResponse;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResultRequest;
import com.example.endpointadmin.model.CommandResultStatus;
import com.example.endpointadmin.model.CommandStatus;
import com.example.endpointadmin.model.CommandType;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointAuditEvent;
import com.example.endpointadmin.model.EndpointCommand;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.model.OsType;
import com.example.endpointadmin.repository.EndpointAuditEventRepository;
import com.example.endpointadmin.repository.EndpointCommandRepository;
import com.example.endpointadmin.repository.EndpointCommandResultRepository;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.security.AesGcmDeviceSecretProtector;
import com.example.endpointadmin.security.DeviceCredentialResult;
import com.example.endpointadmin.testsupport.IsolatedH2DataJpaTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AUDIT-002 - what the audit chain says about a command between the request and
 * its result. Handing a claim out must never read as the agent having it.
 */
@IsolatedH2DataJpaTest
@Import({
        CommandReceiptAuditTest.MovableClock.class,
        EndpointAgentCommandService.class,
        EndpointAgentCommandMetrics.class,
        EndpointAuditService.class,
        com.example.endpointadmin.audit.NoOpAuditChainLock.class,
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
class CommandReceiptAuditTest {

    private static final UUID TENANT = UUID.fromString("aaaaaaaa-0002-0002-0002-aaaaaaaaaaaa");
    private static final String CLAIM = "ENDPOINT_COMMAND_CLAIM_ISSUED";
    private static final String RESULT = "ENDPOINT_COMMAND_RESULT_RECORDED";
    private static final String REJECTED = "ENDPOINT_COMMAND_RESULT_REJECTED";

    private static Instant now;

    @TestConfiguration
    static class MovableClock {
        @Bean
        Clock clock() {
            return new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return now;
                }
            };
        }
    }

    @Autowired
    private EndpointAgentCommandService service;
    @Autowired
    private EndpointDeviceRepository deviceRepository;
    @Autowired
    private EndpointCommandRepository commandRepository;
    @Autowired
    private EndpointCommandResultRepository resultRepository;
    @Autowired
    private EndpointAuditEventRepository auditRepository;
    @Autowired
    private EndpointCommandSecretService commandSecretService;

    private EndpointDevice device;

    @BeforeEach
    void setUp() {
        now = Instant.parse("2026-12-24T08:00:00Z");
        device = device();
    }

    @Test
    void handingOutAClaimIsNotRecordedAsTheAgentsReceipt() {
        EndpointCommand command = command(device, CommandType.LOCK_USER_LOGIN);

        AgentCommandResponse claim = claim();

        List<EndpointAuditEvent> events = events(command);
        assertThat(events).extracting(EndpointAuditEvent::getEventType).containsExactly(CLAIM);
        EndpointAuditEvent event = events.get(0);
        assertThat(event.getMetadata()).isEqualTo(Map.of(
                "commandType", "LOCK_USER_LOGIN",
                "requesterSource", "COMMAND_ISSUER",
                "requestedBy", "requesting-admin",
                "commandIssuedBy", "requesting-admin",
                "claimId", claim.claimId(),
                "attemptNumber", 1,
                "agentReceipt", "NOT_CONFIRMED",
                "claimExpiresAt", "2026-12-24T08:05:00Z"));
        assertThat(event.getPerformedBySubject()).isEqualTo(device.getId().toString());
        assertThat(event.getCorrelationId()).isEqualTo(command.getIdempotencyKey());
        assertThat(event.getBeforeState()).isEqualTo(Map.of("status", "QUEUED"));
        assertThat(event.getAfterState()).isEqualTo(Map.of("status", "DELIVERED"));
    }

    @Test
    void anEmptyPollRecordsNothing() {
        assertThat(service.claimNext(principal())).isEmpty();
        assertThat(auditRepository.findAll()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(CommandResultStatus.class)
    void aResultConfirmsTheReceiptOnceAndPointsAtTheStoredResult(CommandResultStatus status) {
        EndpointCommand command = command(device, CommandType.LOCK_USER_LOGIN);
        AgentCommandResponse claim = claim();

        submit(claim, claim.attemptNumber(), status, Map.of("lock", Map.of("ratio", 1.0E7)));
        submit(claim, claim.attemptNumber(), status, Map.of("lock", Map.of("ratio", 2)));

        List<EndpointAuditEvent> events = events(command);
        assertThat(events).extracting(EndpointAuditEvent::getEventType).containsExactly(CLAIM, RESULT);
        var stored = resultRepository.findByCommand_Id(command.getId()).orElseThrow();
        EndpointAuditEvent event = events.get(1);
        assertThat(event.getMetadata()).isEqualTo(Map.ofEntries(
                Map.entry("commandType", "LOCK_USER_LOGIN"),
                Map.entry("requesterSource", "COMMAND_ISSUER"),
                Map.entry("requestedBy", "requesting-admin"),
                Map.entry("commandIssuedBy", "requesting-admin"),
                Map.entry("claimId", claim.claimId()),
                Map.entry("attemptNumber", 1),
                Map.entry("agentReceipt", "CONFIRMED_BY_RESULT"),
                Map.entry("agentResultStatus", status.name()),
                Map.entry("resultId", stored.getId().toString()),
                Map.entry("resultSha256", CommandReceiptEvidence.resultSha256(stored)),
                Map.entry("resultDigestVersion", 1),
                Map.entry("agentStartedAt", "2026-12-24T07:59:55Z"),
                Map.entry("agentFinishedAt", "2026-12-24T08:00:00Z")));
        assertThat(event.getPerformedBySubject()).isEqualTo(device.getId().toString());
        assertThat(event.getBeforeState()).isEqualTo(Map.of("status", "DELIVERED"));
        assertThat(event.getAfterState()).isEqualTo(Map.of("status",
                status == CommandResultStatus.SUCCEEDED ? "SUCCEEDED" : "FAILED"));
    }

    @Test
    void aSecondDeliveryIsLinkedToTheFirstAndTheLateFirstResultConfirmsNothing() {
        EndpointCommand command = command(device, CommandType.LOCK_USER_LOGIN);
        AgentCommandResponse first = claim();
        now = now.plus(Duration.ofSeconds(301));
        AgentCommandResponse second = claim();

        assertThatThrownBy(() -> submit(first, 1, CommandResultStatus.SUCCEEDED, null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");

        List<EndpointAuditEvent> events = events(command);
        assertThat(events).extracting(EndpointAuditEvent::getEventType).containsExactly(CLAIM, CLAIM);
        assertThat(events.get(0).getMetadata()).doesNotContainKey("previousClaimId");
        assertThat(events.get(1).getMetadata())
                .containsEntry("previousClaimId", first.claimId())
                .containsEntry("claimId", second.claimId())
                .containsEntry("attemptNumber", 2)
                .containsEntry("agentReceipt", "NOT_CONFIRMED");
        assertThat(events.get(1).getBeforeState()).isEqualTo(Map.of("status", "DELIVERED"));
    }

    @Test
    void anOlderAgentThatSendsNoAttemptNumberIsStillLinked() {
        EndpointCommand command = command(device, CommandType.LOCK_USER_LOGIN);
        AgentCommandResponse claim = claim();

        service.submitResult(principal(), claim.commandId(), new AgentCommandResultRequest(
                claim.claimId(), null, CommandResultStatus.SUCCEEDED, null, null, null, null, null, null, null));

        assertThat(events(command).get(1).getMetadata())
                .containsEntry("claimId", claim.claimId())
                .containsEntry("attemptNumber", 1)
                .doesNotContainKeys("agentStartedAt", "agentFinishedAt");
    }

    @Test
    void aRefusedResultConfirmsTheReceiptButClaimsNoStoredResult() {
        EndpointCommand command = command(device, CommandType.COLLECT_BACKUP_DRYRUN);
        AgentCommandResponse claim = claim();

        assertThatThrownBy(() -> submit(claim, 1, CommandResultStatus.SUCCEEDED, null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("400");
        // the agent then sends its FAILED fallback, which finds the command closed
        assertThatThrownBy(() -> submit(claim, 1, CommandResultStatus.FAILED, null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");

        List<EndpointAuditEvent> events = events(command);
        assertThat(events).extracting(EndpointAuditEvent::getEventType).containsExactly(CLAIM, REJECTED);
        assertThat(events.get(1).getMetadata()).isEqualTo(Map.of(
                "commandType", "COLLECT_BACKUP_DRYRUN",
                "requesterSource", "NOT_DETERMINED",
                "commandIssuedBy", "requesting-admin",
                "claimId", claim.claimId(),
                "attemptNumber", 1,
                "agentReceipt", "CONFIRMED_BY_RESULT",
                "agentResultStatus", "SUCCEEDED"));
        assertThat(events.get(1).getAfterState()).isEqualTo(Map.of("status", "FAILED"));
        assertThat(resultRepository.findByCommand_Id(command.getId())).isEmpty();
    }

    @Test
    void anInstallKeepsItsOneResultEventAndCarriesTheSameEvidence() {
        EndpointCommand command = command(device, CommandType.INSTALL_SOFTWARE);
        AgentCommandResponse claim = claim();

        submit(claim, 1, CommandResultStatus.SUCCEEDED, null);

        List<EndpointAuditEvent> events = events(command);
        assertThat(events).extracting(EndpointAuditEvent::getEventType)
                .containsExactly(CLAIM, "ENDPOINT_INSTALL_RESULT_RECORDED");
        var stored = resultRepository.findByCommand_Id(command.getId()).orElseThrow();
        assertThat(events.get(1).getMetadata())
                .containsEntry("catalogPackageId", "7zip.7zip")
                .containsEntry("claimId", claim.claimId())
                .containsEntry("agentReceipt", "CONFIRMED_BY_RESULT")
                .containsEntry("resultId", stored.getId().toString())
                .containsEntry("resultSha256", CommandReceiptEvidence.resultSha256(stored));
    }

    @Test
    void noEventCarriesTheSecretOrTheAgentsFreeText() {
        EndpointCommand command = command(device, CommandType.CHANGE_LOCAL_PASSWORD);
        commandSecretService.createLocalPasswordSecret(TENANT, device, command, "Secret-Value-1!",
                now.plusSeconds(3600), "requesting-admin", "local.admin", "test");
        AgentCommandResponse claim = claim();
        assertThat(claim.payload().toString()).contains("Secret-Value-1!");

        service.submitResult(principal(), claim.commandId(), new AgentCommandResultRequest(
                claim.claimId(), 1, CommandResultStatus.FAILED, "free-summary", Map.of("free", "free-detail"),
                "CODE", "free-error", 1, null, null));

        List<EndpointAuditEvent> events = events(command);
        assertThat(events).extracting(EndpointAuditEvent::getEventType).contains(CLAIM, RESULT);
        assertThat(events).allSatisfy(event -> assertThat(
                "" + event.getMetadata() + event.getBeforeState() + event.getAfterState())
                .doesNotContain("Secret-Value-1!", "free-"));
    }

    private AgentCommandResponse claim() {
        return service.claimNext(principal()).orElseThrow();
    }

    private void submit(AgentCommandResponse claim, Integer attempt, CommandResultStatus status,
                        Map<String, Object> details) {
        service.submitResult(principal(), claim.commandId(), new AgentCommandResultRequest(
                claim.claimId(), attempt, status, "done", details, null, null, 0, now.minusSeconds(5), now));
    }

    private DeviceCredentialResult principal() {
        return new DeviceCredentialResult(device.getId().toString(), UUID.randomUUID().toString(), now);
    }

    private List<EndpointAuditEvent> events(EndpointCommand command) {
        return auditRepository.findAll().stream()
                .filter(event -> event.getCommand().getId().equals(command.getId()))
                .sorted(Comparator.comparing(EndpointAuditEvent::getOccurredAt))
                .toList();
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
        device.setLastSeenAt(now);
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
                "preflightDecision", "PASS", "preflightDecisionAt", now.toString()));
        command.setPriority(10);
        command.setAttemptCount(0);
        command.setMaxAttempts(3);
        command.setIssuedBySubject("requesting-admin");
        command.setVisibleAfterAt(now.minusSeconds(60));
        command.setIssuedAt(now.minusSeconds(120));
        return commandRepository.saveAndFlush(command);
    }
}
