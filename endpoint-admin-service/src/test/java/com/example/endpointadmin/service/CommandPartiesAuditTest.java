package com.example.endpointadmin.service;

import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.dto.v1.admin.AdminBackupDryrunRequestApproval;
import com.example.endpointadmin.dto.v1.admin.AdminBackupDryrunRequestCreate;
import com.example.endpointadmin.dto.v1.admin.AdminCatalogItemRequest;
import com.example.endpointadmin.dto.v1.admin.AdminManagedRootCreateRequest;
import com.example.endpointadmin.dto.v1.admin.AdminUninstallRequestApproval;
import com.example.endpointadmin.dto.v1.admin.AdminUninstallRequestCreate;
import com.example.endpointadmin.dto.v1.admin.ApproveEndpointCommandRequest;
import com.example.endpointadmin.dto.v1.admin.CreateEndpointCommandRequest;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResponse;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResultRequest;
import com.example.endpointadmin.model.*;
import com.example.endpointadmin.repository.*;
import com.example.endpointadmin.security.AdminTenantContext;
import com.example.endpointadmin.security.AesGcmDeviceSecretProtector;
import com.example.endpointadmin.security.DeviceCredentialResult;
import com.example.endpointadmin.testsupport.IsolatedH2DataJpaTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AUDIT-002 - who asked for a command, who approved it and who issued it are
 * different people, and the claim, result and refusal events must say so. The
 * requests go through the real propose and approve services with two admins.
 */
@IsolatedH2DataJpaTest
@Import({
        TimeConfig.class,
        EndpointUninstallService.class,
        EndpointSoftwareCatalogService.class,
        DetectionRuleValidator.class,
        EndpointBackupDryrunService.class,
        EndpointBackupDryrunRegistryService.class,
        EndpointAdminCommandService.class,
        EndpointInstallPreflightService.class,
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
@TestPropertySource(properties = {
        "endpoint-admin.uninstall.enabled=true",
        "endpoint-admin.backup-dryrun.enabled=true",
        "endpoint-admin.backup-dryrun.allowed-tenant-ids=77777777-0002-0002-0002-777777777777",
        "endpoint-admin.commands.admin-creatable-types=COLLECT_INVENTORY,LOCK_USER_LOGIN"
})
class CommandPartiesAuditTest {

    private static final UUID TENANT = UUID.fromString("77777777-0002-0002-0002-777777777777");
    private static final String REQUESTER = "admin-a";
    private static final String APPROVER = "admin-b";
    private static final String ROOT = "managed_root:77777777-7777-7777-7777-777777777777";
    private static final String CLAIM = "ENDPOINT_COMMAND_CLAIM_ISSUED";
    private static final String RESULT = "ENDPOINT_COMMAND_RESULT_RECORDED";
    private static final String REFUSED = "ENDPOINT_COMMAND_RESULT_REJECTED";

    /** A asked and B approved a separate request, which made B the issuer of the command. */
    private static final Map<String, Object> A_ASKED_B_APPROVED_AND_ISSUED = Map.of(
            "requestedBy", REQUESTER, "approvedBy", APPROVER, "commandIssuedBy", APPROVER,
            "requesterSource", "REQUEST_RECORD");

    @MockitoBean private EndpointEnrollmentService enrollmentService;

    @Autowired private EndpointAgentCommandService agentService;
    @Autowired private EndpointAdminCommandService adminService;
    @Autowired private EndpointUninstallService uninstallService;
    @Autowired private EndpointSoftwareCatalogService catalogService;
    @Autowired private EndpointBackupDryrunService dryrunService;
    @Autowired private EndpointBackupDryrunRegistryService rootService;
    @Autowired private EndpointDeviceRepository deviceRepository;
    @Autowired private EndpointHeartbeatRepository heartbeatRepository;
    @Autowired private EndpointCommandRepository commandRepository;
    @Autowired private EndpointSoftwareCatalogItemRepository catalogRepository;
    @Autowired private EndpointInstallAuditRepository installAuditRepository;
    @Autowired private EndpointBackupDryrunRequestRepository dryrunRequestRepository;
    @Autowired private EndpointAuditEventRepository auditRepository;

    private EndpointDevice device;

    @BeforeEach
    void setUp() {
        device = new EndpointDevice();
        device.setTenantId(TENANT);
        device.setHostname("PC-" + UUID.randomUUID());
        device.setOsType(OsType.WINDOWS);
        device.setMachineFingerprint("fp-" + UUID.randomUUID());
        device.setStatus(DeviceStatus.ONLINE);
        device.setLastSeenAt(Instant.now());
        device = deviceRepository.saveAndFlush(device);
        EndpointHeartbeat heartbeat = new EndpointHeartbeat();
        heartbeat.setTenantId(TENANT);
        heartbeat.setDevice(device);
        heartbeat.setReceivedAt(Instant.now());
        heartbeat.setPayload(new HashMap<>(Map.of("capabilities",
                List.of("UNINSTALL_SOFTWARE", "COLLECT_BACKUP_DRYRUN"))));
        heartbeatRepository.saveAndFlush(heartbeat);
    }

    @Test
    void anUninstallNamesTheRequesterAndTheApproverOnTheClaimAndTheResult() {
        UUID command = uninstall();
        submit(claim(command), null);

        assertThat(parties(command, CLAIM)).isEqualTo(A_ASKED_B_APPROVED_AND_ISSUED);
        assertThat(parties(command, "ENDPOINT_UNINSTALL_RESULT_RECORDED")).isEqualTo(A_ASKED_B_APPROVED_AND_ISSUED);
    }

    @Test
    void aRefusedUninstallResultNamesTheSamePeople() {
        UUID command = uninstall();
        AgentCommandResponse claim = claim(command);

        assertThatThrownBy(() -> submit(claim, Map.of("licenseKey", "x")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("400");

        assertThat(parties(command, REFUSED)).isEqualTo(A_ASKED_B_APPROVED_AND_ISSUED);
    }

    @Test
    void aBackupDryRunNamesTheRequesterAndTheApproverOnTheClaimAndTheResult() {
        UUID command = dryrun(REQUESTER);
        submit(claim(command), Map.of("backupDryRun", manifest()));

        assertThat(parties(command, CLAIM)).isEqualTo(A_ASKED_B_APPROVED_AND_ISSUED);
        assertThat(parties(command, RESULT)).isEqualTo(A_ASKED_B_APPROVED_AND_ISSUED);
    }

    @Test
    void aRefusedBackupDryRunResultNamesTheSamePeople() {
        UUID command = dryrun(REQUESTER);
        AgentCommandResponse claim = claim(command);

        assertThatThrownBy(() -> submit(claim, null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("400");

        assertThat(parties(command, REFUSED)).isEqualTo(A_ASKED_B_APPROVED_AND_ISSUED);
    }

    @Test
    void anApprovedGenericCommandWasRequestedAndIssuedByOneAdminAndApprovedByAnother() {
        UUID command = adminService.createCommand(admin(REQUESTER), device.getId(),
                new CreateEndpointCommandRequest(CommandType.LOCK_USER_LOGIN, null, "lock",
                        Map.of("username", "someone"), null, null, null, null, null)).id();
        adminService.approveCommand(admin(APPROVER), command,
                new ApproveEndpointCommandRequest(ApprovalDecision.APPROVE, null));
        submit(claim(command), null);

        Map<String, Object> expected = Map.of("requestedBy", REQUESTER, "approvedBy", APPROVER,
                "commandIssuedBy", REQUESTER, "requesterSource", "COMMAND_ISSUER");
        assertThat(parties(command, CLAIM)).isEqualTo(expected);
        assertThat(parties(command, RESULT)).isEqualTo(expected);
    }

    @Test
    void anInstallThatNeededNoApprovalNamesNoApprover() {
        UUID command = seed(CommandType.INSTALL_SOFTWARE, REQUESTER);
        submit(claim(command), null);

        Map<String, Object> expected = Map.of("requestedBy", REQUESTER,
                "commandIssuedBy", REQUESTER, "requesterSource", "COMMAND_ISSUER");
        assertThat(parties(command, CLAIM)).isEqualTo(expected);
        assertThat(parties(command, "ENDPOINT_INSTALL_RESULT_RECORDED")).isEqualTo(expected);
    }

    @Test
    void aCommandWithoutItsRequestDoesNotPassTheIssuerOffAsTheRequester() {
        Map<String, Object> expected = Map.of("commandIssuedBy", APPROVER, "requesterSource", "NOT_DETERMINED");

        UUID dryrun = seed(CommandType.COLLECT_BACKUP_DRYRUN, APPROVER);
        claim(dryrun);
        assertThat(parties(dryrun, CLAIM)).isEqualTo(expected);

        UUID uninstall = seed(CommandType.UNINSTALL_SOFTWARE, APPROVER);
        claim(uninstall);
        assertThat(parties(uninstall, CLAIM)).isEqualTo(expected);
    }

    @Test
    void twoRequestsThatClaimOneCommandNameNobody() {
        UUID dryrun = dryrun(REQUESTER);
        EndpointBackupDryrunRequest first = dryrunRequestRepository.findAll().get(0);
        EndpointBackupDryrunRequest second = new EndpointBackupDryrunRequest();
        second.setId(UUID.randomUUID());
        second.setTenantId(TENANT);
        second.setDeviceId(device.getId());
        second.setCommandId(dryrun);
        second.setState(BackupDryrunRequestState.APPROVED);
        second.setIdempotencyKey("second");
        second.setAllowlistProfileId("profile-1");
        second.setReason("second");
        second.setRootsSnapshot(first.getRootsSnapshot());
        second.setCreatedBy("admin-c");
        second.setApprovedBy(APPROVER);
        second.setCreatedAt(Instant.now());
        second.setStateUpdatedAt(Instant.now());
        dryrunRequestRepository.saveAndFlush(second);
        claim(dryrun);

        assertThat(parties(dryrun, CLAIM))
                .isEqualTo(Map.of("commandIssuedBy", APPROVER, "requesterSource", "NOT_DETERMINED"));
    }

    @Test
    void aCallThatCarriedNoSubjectNamesNobody() {
        UUID generic = adminService.createCommand(admin(null), device.getId(),
                new CreateEndpointCommandRequest(CommandType.COLLECT_INVENTORY, null, "inventory",
                        null, 1, null, null, null, null)).id();
        claim(generic);
        assertThat(parties(generic, CLAIM)).isEqualTo(Map.of("requesterSource", "NOT_DETERMINED"));

        UUID dryrun = dryrun(null);
        claim(dryrun);
        assertThat(parties(dryrun, CLAIM)).isEqualTo(Map.of("approvedBy", APPROVER,
                "commandIssuedBy", APPROVER, "requesterSource", "NOT_DETERMINED"));
    }

    // -- the real request paths ------------------------------------------------

    private UUID uninstall() {
        String slug = "seven-zip-" + UUID.randomUUID().toString().substring(0, 8);
        catalogService.createCatalogItem(admin("author"), new AdminCatalogItemRequest(slug, CatalogProvider.WINGET,
                CatalogSourceType.WINGET, "winget", CatalogSourceTrust.WINGET_COMMUNITY_REVIEWED, "7zip.7zip",
                "7-Zip", "7-Zip", CatalogVersionPolicyType.LATEST, null, CatalogInstallerType.WINGET_SILENT,
                CatalogSilentArgsPolicy.VENDOR_RECOMMENDED, null, null,
                new HashMap<>(Map.of("type", "WINGET_PACKAGE", "wingetPackageId", "7zip.7zip")), CatalogRiskTier.LOW));
        EndpointSoftwareCatalogItem item = catalogRepository.findByTenantIdAndId(TENANT,
                catalogService.approveCatalogItem(admin("reviewer"), slug).id()).orElseThrow();
        item.setUninstallSupported(true);
        item.setDetectionRule(new HashMap<>(Map.of("type", "REGISTRY_UNINSTALL",
                "displayName", "7-Zip", "displayNameMatch", "EXACT",
                "publisher", "Igor Pavlov", "publisherMatch", "EXACT")));
        catalogRepository.saveAndFlush(item);
        EndpointInstallAudit installed = new EndpointInstallAudit();
        installed.setTenantId(TENANT);
        installed.setOrgId(TENANT);
        installed.setDeviceId(device.getId());
        installed.setCommandId(UUID.randomUUID());
        installed.setCatalogItemId(item.getId());
        installed.setCatalogPackageId("7zip.7zip");
        installed.setCatalogRowVersion(0L);
        installed.setPreflightDecision(InstallPreflightDecisionRecorded.PASS);
        installed.setPreflightDecisionAt(Instant.now());
        installed.setActorSubject("installer");
        installed.setResultStatus(CommandResultStatus.SUCCEEDED);
        installed.setPostVerification(InstallPostVerification.SATISFIED);
        installed.setReportedAt(Instant.now());
        installed.setStartedAt(Instant.now());
        installed.setFinishedAt(Instant.now());
        installed.setRedactedPayload(new HashMap<>());
        installed.setPostVerificationEvidence(new HashMap<>());
        installAuditRepository.saveAndFlush(installed);

        UUID request = uninstallService.propose(admin(REQUESTER), device.getId(),
                new AdminUninstallRequestCreate(slug, null, "remove")).requestId();
        return uninstallService.approve(admin(APPROVER), device.getId(), request,
                new AdminUninstallRequestApproval("agreed")).commandId();
    }

    private UUID dryrun(String requester) {
        rootService.register(admin("author"),
                new AdminManagedRootCreateRequest(ROOT, "managed/it-folder", "C:\\Data\\Shared", true));
        UUID request = dryrunService.propose(admin(requester), device.getId(),
                new AdminBackupDryrunRequestCreate(List.of(ROOT), "profile-1", "eligibility", null)).id();
        return dryrunService.approve(admin(APPROVER), device.getId(), request,
                new AdminBackupDryrunRequestApproval(null)).commandId();
    }

    private Map<String, Object> manifest() {
        return Map.of("manifest_version", "1", "dc_ea_tier", "DC-EA-1",
                "device_id", device.getId().toString(), "tenant_id", TENANT.toString(),
                "generated_at", "2026-06-14T21:00:00Z", "allowlist_profile_id", "profile-1",
                "scope", Map.of("managed_data_roots", List.of(ROOT), "byod", false),
                "entries", List.of(Map.of("path_class", "managed/it-folder", "root_ref", ROOT,
                        "relative_depth", 2, "extension_type", "doc", "size_bytes", 123,
                        "mtime_bucket", "P7D", "owner_scope_marker", "company", "file_count", 1)),
                "aggregate", Map.of("total_eligible_count", 1, "total_eligible_size_bytes", 123,
                        "denied_count", 0, "denied_classes", List.of(),
                        "container_count", 0, "unresolved_path_count", 0));
    }

    private UUID seed(CommandType type, String issuer) {
        EndpointCommand command = new EndpointCommand();
        command.setTenantId(TENANT);
        command.setDevice(device);
        command.setCommandType(type);
        command.setIdempotencyKey("key-" + UUID.randomUUID());
        command.setStatus(CommandStatus.QUEUED);
        command.setPayload(Map.of("catalogItemId", "7zip-stable", "catalogItemUuid", UUID.randomUUID().toString(),
                "catalogPackageId", "7zip.7zip", "catalogRowVersion", 1,
                "preflightDecision", "PASS", "preflightDecisionAt", Instant.now().toString()));
        command.setPriority(10);
        command.setAttemptCount(0);
        command.setMaxAttempts(3);
        command.setIssuedBySubject(issuer);
        command.setVisibleAfterAt(Instant.now().minusSeconds(60));
        command.setIssuedAt(Instant.now().minusSeconds(120));
        return commandRepository.saveAndFlush(command).getId();
    }

    private static AdminTenantContext admin(String subject) {
        return new AdminTenantContext(TENANT, subject);
    }

    private AgentCommandResponse claim(UUID command) {
        AgentCommandResponse claim = agentService.claimNext(principal()).orElseThrow();
        assertThat(claim.commandId()).isEqualTo(command);
        return claim;
    }

    private void submit(AgentCommandResponse claim, Map<String, Object> details) {
        agentService.submitResult(principal(), claim.commandId(), new AgentCommandResultRequest(claim.claimId(),
                claim.attemptNumber(), CommandResultStatus.SUCCEEDED, "done", details, null, null, 0, null, null));
    }

    private DeviceCredentialResult principal() {
        return new DeviceCredentialResult(device.getId().toString(), UUID.randomUUID().toString(), Instant.now());
    }

    /** Only the keys that name people. */
    private Map<String, Object> parties(UUID command, String eventType) {
        List<EndpointAuditEvent> events = auditRepository.findAll().stream()
                .filter(event -> event.getCommand() != null && event.getCommand().getId().equals(command)
                        && event.getEventType().equals(eventType))
                .toList();
        assertThat(events).hasSize(1);
        Map<String, Object> parties = new TreeMap<>(events.get(0).getMetadata());
        parties.keySet().retainAll(List.of("requestedBy", "approvedBy", "commandIssuedBy", "requesterSource"));
        return parties;
    }
}
