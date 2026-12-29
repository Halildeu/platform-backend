package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.AuditIntegrityVerifier;
import com.example.endpointadmin.audit.PgAdvisoryAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.dto.v1.admin.AdminBackupDryrunRequestApproval;
import com.example.endpointadmin.dto.v1.admin.AdminBackupDryrunRequestCreate;
import com.example.endpointadmin.dto.v1.admin.AdminCatalogItemRequest;
import com.example.endpointadmin.dto.v1.admin.AdminManagedRootCreateRequest;
import com.example.endpointadmin.dto.v1.admin.AdminUninstallRequestApproval;
import com.example.endpointadmin.dto.v1.admin.AdminUninstallRequestCreate;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResponse;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResultRequest;
import com.example.endpointadmin.model.*;
import com.example.endpointadmin.repository.*;
import com.example.endpointadmin.security.AdminTenantContext;
import com.example.endpointadmin.security.AesGcmDeviceSecretProtector;
import com.example.endpointadmin.security.DeviceCredentialResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A stored command result is written once. The payload holds Instants, which come
 * back from jsonb as numbers, so comparing it with a copy that went through JSON
 * reports a change on every flush. The updates are counted by a trigger, in the
 * database, on the paths of every result handler.
 */
@Testcontainers
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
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
        PgAdvisoryAuditChainLock.class,
        AuditIntegrityVerifier.class,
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
        "endpoint-admin.backup-dryrun.allowed-tenant-ids=88888888-0002-0002-0002-888888888888"
})
class CommandResultSingleWritePostgresIntegrationTest {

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

    private static final UUID TENANT = UUID.fromString("88888888-0002-0002-0002-888888888888");
    private static final String REQUESTER = "admin-a";
    private static final String APPROVER = "admin-b";
    private static final String ROOT = "managed_root:88888888-8888-8888-8888-888888888888";
    private static final Instant STARTED = Instant.parse("2026-12-24T07:00:00.123456789Z");
    private static final Instant FINISHED = Instant.parse("2026-12-24T07:00:05Z");

    @MockitoBean private EndpointEnrollmentService enrollmentService;

    @Autowired private EndpointAgentCommandService agentService;
    @Autowired private EndpointUninstallService uninstallService;
    @Autowired private EndpointSoftwareCatalogService catalogService;
    @Autowired private EndpointBackupDryrunService dryrunService;
    @Autowired private EndpointBackupDryrunRegistryService rootService;
    @Autowired private EndpointDeviceRepository deviceRepository;
    @Autowired private EndpointCommandSecretService secretService;
    @Autowired private EndpointHeartbeatRepository heartbeatRepository;
    @Autowired private EndpointCommandRepository commandRepository;
    @Autowired private EndpointCommandResultRepository resultRepository;
    @Autowired private EndpointSoftwareCatalogItemRepository catalogRepository;
    @Autowired private EndpointInstallAuditRepository installAuditRepository;
    @Autowired private AuditIntegrityVerifier verifier;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    private EndpointDevice device;

    @BeforeEach
    void setUp() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS result_updates (command_id uuid, changed boolean)");
        jdbc.execute("CREATE OR REPLACE FUNCTION count_result_update() RETURNS trigger LANGUAGE plpgsql AS $$ "
                + "BEGIN INSERT INTO result_updates VALUES (NEW.command_id, NEW IS DISTINCT FROM OLD); "
                + "RETURN NEW; END $$");
        jdbc.execute("CREATE OR REPLACE TRIGGER count_result_updates BEFORE UPDATE ON endpoint_command_results "
                + "FOR EACH ROW EXECUTE FUNCTION count_result_update()");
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

    /** The certificate renewal is the one type whose accepted success needs a live enrollment. */
    @ParameterizedTest
    @EnumSource(value = CommandType.class, mode = EnumSource.Mode.EXCLUDE, names = "RENEW_TPM_CERTIFICATE")
    void aResultOfAnyTypeIsInsertedAndNotUpdated(CommandType type) {
        UUID command = switch (type) {
            case UNINSTALL_SOFTWARE -> uninstall();
            case COLLECT_BACKUP_DRYRUN -> dryrun();
            default -> seed(type);
        };
        submit(command, CommandResultStatus.SUCCEEDED, switch (type) {
            case COLLECT_BACKUP_DRYRUN -> Map.of("backupDryRun", manifest());
            case COLLECT_INVENTORY -> json("{\"inventory\":{\"hardware\":{\"schemaVersion\":1,\"supported\":true,"
                    + "\"collectedAt\":\"" + Instant.now().minusSeconds(60) + "\"}}}");
            case INSTALL_SOFTWARE, UNINSTALL_SOFTWARE -> null;
            default -> json("{\"count\":1,\"large\":9007199254740993,\"ratio\":0.1,\"none\":null,\"list\":[1.5,true]}");
        });

        assertThat(updates(command)).isEmpty();
        assertThat(verifier.verifyTenant(TENANT).valid()).isTrue();
    }

    @Test
    void aFailedResultIsNotUpdatedEither() {
        UUID command = seed(CommandType.LOCK_USER_LOGIN);
        submit(command, CommandResultStatus.FAILED, null);

        assertThat(updates(command)).isEmpty();
    }

    @Test
    void theStoredTimesKeepTheirFormAndPrecision() {
        UUID command = seed(CommandType.LOCK_USER_LOGIN);
        submit(command, CommandResultStatus.SUCCEEDED, json("{\"ratio\":0.1}"));

        assertThat(jdbc.queryForObject("SELECT (result_payload - 'claimId')::text FROM endpoint_command_results "
                + "WHERE command_id = ?", String.class, command)).isEqualTo(
                "{\"details\": {\"ratio\": 0.1}, \"summary\": \"done\", \"startedAt\": 1798095600.123456789, "
                        + "\"finishedAt\": 1798095605.000000000, \"attemptNumber\": 1}");
    }

    @Test
    void aReplacedPayloadIsStillWritten() {
        UUID command = seed(CommandType.LOCK_USER_LOGIN);
        submit(command, CommandResultStatus.SUCCEEDED, null);

        change(command, result -> result.setResultPayload(new HashMap<>(Map.of("summary", "corrected"))));

        assertThat(updates(command)).containsExactly(true);
        assertThat(resultRepository.findByCommand_Id(command).orElseThrow().getResultPayload())
                .isEqualTo(Map.of("summary", "corrected"));
    }

    @Test
    void aChangeInsideThePayloadIsStillWritten() {
        UUID command = seed(CommandType.LOCK_USER_LOGIN);
        submit(command, CommandResultStatus.SUCCEEDED, json("{\"list\":[{\"a\":1}]}"));
        jdbc.update("DELETE FROM result_updates");

        change(command, result -> inside(result).put("a", 2));

        assertThat(updates(command)).containsExactly(true);
        assertThat(inside(resultRepository.findByCommand_Id(command).orElseThrow())).isEqualTo(Map.of("a", 2));
    }

    @Test
    void anotherColumnCanStillChange() {
        UUID command = seed(CommandType.LOCK_USER_LOGIN);
        submit(command, CommandResultStatus.SUCCEEDED, null);
        jdbc.update("DELETE FROM result_updates");

        change(command, result -> result.setErrorMessage("note"));

        assertThat(updates(command)).containsExactly(true);
        assertThat(resultRepository.findByCommand_Id(command).orElseThrow().getErrorMessage()).isEqualTo("note");
    }

    @Test
    void readingAStoredResultWritesNothing() {
        UUID command = seed(CommandType.LOCK_USER_LOGIN);
        submit(command, CommandResultStatus.SUCCEEDED, json("{\"ratio\":0.1,\"list\":[1.5]}"));
        jdbc.update("DELETE FROM result_updates");

        change(command, result -> assertThat(result.getResultPayload()).containsKey("details"));

        assertThat(updates(command)).isEmpty();
    }

    @Test
    void aChangeInsideAnotherEntitysJsonMapIsStillWritten() {
        UUID id = heartbeatRepository.findAll().stream()
                .filter(heartbeat -> heartbeat.getDevice().getId().equals(device.getId()))
                .findFirst().orElseThrow().getId();

        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                heartbeatRepository.findById(id).orElseThrow().getPayload().put("added", 1));

        assertThat(heartbeatRepository.findById(id).orElseThrow().getPayload()).containsEntry("added", 1);
    }

    // -- helpers ---------------------------------------------------------------

    /** One entry per UPDATE of the row; true if it changed something. */
    private List<Boolean> updates(UUID command) {
        return jdbc.queryForList("SELECT changed FROM result_updates WHERE command_id = ?", Boolean.class, command);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> inside(EndpointCommandResult result) {
        return ((List<Map<String, Object>>) ((Map<String, Object>) result.getResultPayload().get("details"))
                .get("list")).get(0);
    }

    private void change(UUID command, Consumer<EndpointCommandResult> change) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            change.accept(resultRepository.findByCommand_Id(command).orElseThrow());
            resultRepository.flush();
        });
    }

    private void submit(UUID command, CommandResultStatus status, Map<String, Object> details) {
        DeviceCredentialResult principal = new DeviceCredentialResult(
                device.getId().toString(), UUID.randomUUID().toString(), Instant.now());
        AgentCommandResponse claim = agentService.claimNext(principal).orElseThrow();
        assertThat(claim.commandId()).isEqualTo(command);
        agentService.submitResult(principal, command, new AgentCommandResultRequest(claim.claimId(),
                claim.attemptNumber(), status, "done", details, null, null, 0, STARTED, FINISHED));
    }

    /** As the agent's body arrives: read from JSON. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(String body) {
        try {
            return new ObjectMapper().readValue(body, Map.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    private EndpointSoftwareCatalogItem catalogItem() {
        String slug = "seven-zip-" + UUID.randomUUID().toString().substring(0, 8);
        catalogService.createCatalogItem(admin("author"), new AdminCatalogItemRequest(slug, CatalogProvider.WINGET,
                CatalogSourceType.WINGET, "winget", CatalogSourceTrust.WINGET_COMMUNITY_REVIEWED, "7zip.7zip",
                "7-Zip", "7-Zip", CatalogVersionPolicyType.LATEST, null, CatalogInstallerType.WINGET_SILENT,
                CatalogSilentArgsPolicy.VENDOR_RECOMMENDED, null, null,
                new HashMap<>(Map.of("type", "WINGET_PACKAGE", "wingetPackageId", "7zip.7zip")), CatalogRiskTier.LOW));
        return catalogRepository.findByTenantIdAndId(TENANT,
                catalogService.approveCatalogItem(admin("reviewer"), slug).id()).orElseThrow();
    }

    private UUID uninstall() {
        EndpointSoftwareCatalogItem item = catalogItem();
        item.setUninstallSupported(true);
        item.setDetectionRule(new HashMap<>(Map.of("type", "REGISTRY_UNINSTALL",
                "displayName", "7-Zip", "displayNameMatch", "EXACT",
                "publisher", "Igor Pavlov", "publisherMatch", "EXACT")));
        catalogRepository.saveAndFlush(item);
        EndpointCommand installedBy = commandRepository.findById(seed(CommandType.INSTALL_SOFTWARE)).orElseThrow();
        installedBy.setStatus(CommandStatus.SUCCEEDED);
        commandRepository.saveAndFlush(installedBy);
        EndpointInstallAudit installed = new EndpointInstallAudit();
        installed.setTenantId(TENANT);
        installed.setOrgId(TENANT);
        installed.setDeviceId(device.getId());
        installed.setCommandId(installedBy.getId());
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
                new AdminUninstallRequestCreate(item.getCatalogItemId(), null, "remove")).requestId();
        return uninstallService.approve(admin(APPROVER), device.getId(), request,
                new AdminUninstallRequestApproval("agreed")).commandId();
    }

    private UUID dryrun() {
        rootService.register(admin("author"),
                new AdminManagedRootCreateRequest(ROOT, "managed/it-folder", "C:\\Data\\Shared", true));
        UUID request = dryrunService.propose(admin(REQUESTER), device.getId(),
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

    private UUID seed(CommandType type) {
        EndpointCommand command = new EndpointCommand();
        command.setTenantId(TENANT);
        command.setDevice(device);
        command.setCommandType(type);
        command.setIdempotencyKey("key-" + UUID.randomUUID());
        command.setStatus(CommandStatus.QUEUED);
        command.setPayload(Map.of("catalogItemId", "7zip-stable",
                "packageId", "7zip.7zip", "provider", "WINGET", "catalogItemUuid", catalogItem().getId().toString(),
                "catalogPackageId", "7zip.7zip", "catalogRowVersion", 1,
                "preflightDecision", "PASS", "preflightDecisionAt", Instant.now().toString()));
        command.setPriority(10);
        command.setAttemptCount(0);
        command.setMaxAttempts(3);
        command.setIssuedBySubject(REQUESTER);
        command.setVisibleAfterAt(Instant.now().minusSeconds(60));
        command.setIssuedAt(Instant.now().minusSeconds(120));
        command = commandRepository.saveAndFlush(command);
        if (type == CommandType.CHANGE_LOCAL_PASSWORD) {
            secretService.createLocalPasswordSecret(TENANT, device, command, "Secret-Value-1!",
                    Instant.now().plusSeconds(3600), REQUESTER, "local.admin", "test");
        }
        return command.getId();
    }

    private static AdminTenantContext admin(String subject) {
        return new AdminTenantContext(TENANT, subject);
    }
}
