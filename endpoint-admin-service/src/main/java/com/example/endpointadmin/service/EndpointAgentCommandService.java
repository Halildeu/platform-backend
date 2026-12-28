package com.example.endpointadmin.service;

import com.example.endpointadmin.config.ConditionalOnPrimaryEndpointPlane;
import com.example.endpointadmin.audit.AuditChainLock;
import com.example.endpointadmin.audit.CommandReceiptEvidence;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResponse;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResultRequest;
import com.example.endpointadmin.model.ApprovalStatus;
import com.example.endpointadmin.model.CommandResultStatus;
import com.example.endpointadmin.model.CommandStatus;
import com.example.endpointadmin.model.CommandType;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointCommand;
import com.example.endpointadmin.model.EndpointCommandApproval;
import com.example.endpointadmin.model.EndpointCommandResult;
import com.example.endpointadmin.repository.EndpointCommandRepository;
import com.example.endpointadmin.repository.EndpointBackupDryrunRequestRepository;
import com.example.endpointadmin.repository.EndpointCommandApprovalRepository;
import com.example.endpointadmin.repository.EndpointCommandResultRepository;
import com.example.endpointadmin.repository.EndpointUninstallRequestRepository;
import com.example.endpointadmin.security.DeviceCredentialException;
import com.example.endpointadmin.security.DeviceCredentialResult;
import com.example.endpointadmin.security.DeviceHealthPayloadPolicy;
import com.example.endpointadmin.security.HardwareInventoryPayloadPolicy;
import com.example.endpointadmin.security.HotfixPosturePayloadPolicy;
import com.example.endpointadmin.security.InstallEvidencePayloadPolicy;
import com.example.endpointadmin.security.OutdatedSoftwarePayloadPolicy;
import com.example.endpointadmin.security.SecurityNetworkPayloadPolicy;
import com.example.endpointadmin.security.SoftwareInventoryPayloadPolicy;
import com.example.endpointadmin.security.UninstallEvidencePayloadPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
@ConditionalOnPrimaryEndpointPlane
public class EndpointAgentCommandService {

    // QUEUED commands are retry-visible but not actively held; only live claims
    // count against tenant-wide install concurrency.
    private static final List<CommandStatus> ACTIVE_INSTALL_CLAIM_STATUSES = List.of(
            CommandStatus.DELIVERED,
            CommandStatus.ACKED,
            CommandStatus.RUNNING);
    private static final Set<String> TPM_RENEWAL_RESULT_FIELDS = Set.of(
            "enrollmentId",
            "certificateSha256",
            "certificateNotAfter",
            "renewedAt");
    private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern TPM_RENEWAL_ERROR_CODE_PATTERN =
            Pattern.compile("^TPM_RENEWAL_[A-Z0-9_]{1,96}$");

    private final EndpointCommandRepository commandRepository;
    private final EndpointCommandResultRepository resultRepository;
    private final SoftwareInventoryPayloadPolicy inventoryPayloadPolicy;
    private final InstallEvidencePayloadPolicy installEvidencePayloadPolicy;
    private final HardwareInventoryPayloadPolicy hardwareInventoryPayloadPolicy;
    private final DeviceHealthPayloadPolicy deviceHealthPayloadPolicy;
    private final OutdatedSoftwarePayloadPolicy outdatedSoftwarePayloadPolicy;
    private final HotfixPosturePayloadPolicy hotfixPosturePayloadPolicy;
    private final com.example.endpointadmin.security.DiagnosticsPayloadPolicy diagnosticsPayloadPolicy;
    private final com.example.endpointadmin.security.ServicesPayloadPolicy servicesPayloadPolicy;
    private final com.example.endpointadmin.security.StartupExposurePayloadPolicy startupExposurePayloadPolicy;
    private final com.example.endpointadmin.security.AppControlPayloadPolicy appControlPayloadPolicy;
    private final SecurityNetworkPayloadPolicy securityNetworkPayloadPolicy;
    private final com.example.endpointadmin.security.BackupDryRunManifestPayloadPolicy backupDryRunManifestPayloadPolicy;
    private final EndpointSoftwareInventoryService softwareInventoryService;
    private final EndpointHardwareInventoryService hardwareInventoryService;
    private final EndpointDeviceHealthService deviceHealthService;
    private final EndpointOutdatedSoftwareService outdatedSoftwareService;
    private final EndpointHotfixPostureService hotfixPostureService;
    private final EndpointDiagnosticsService diagnosticsService;
    private final EndpointServicesService servicesService;
    private final EndpointStartupExposureService startupExposureService;
    private final EndpointAppControlService appControlService;
    private final EndpointInstallAuditService installAuditService;
    private final UninstallEvidencePayloadPolicy uninstallEvidencePayloadPolicy;
    private final EndpointUninstallAuditService uninstallAuditService;
    private final EndpointCommandSecretService commandSecretService;
    private final EndpointAuditService auditService;
    private final AuditChainLock auditChainLock;
    private final EndpointCommandApprovalRepository approvalRepository;
    private final EndpointUninstallRequestRepository uninstallRequestRepository;
    private final EndpointBackupDryrunRequestRepository dryrunRequestRepository;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;
    private final EndpointAgentCommandMetrics commandMetrics;
    private final Clock clock;
    private final Duration claimTtl;

    /**
     * BE-028 first slice — tenant-wide install throttle. A value below one is
     * clamped to one so a misconfigured property cannot silently disable all
     * install dispatch or remove the safety gate.
     */
    @Value("${endpoint-admin.commands.install-max-concurrent:1}")
    private int installMaxConcurrent;

    /**
     * BE-028 first slice — scan beyond the single top-priority candidate so a
     * throttled install command does not starve ordinary commands queued
     * behind it for the same device.
     */
    @Value("${endpoint-admin.commands.claim-candidate-scan-limit:10}")
    private int claimCandidateScanLimit;

    public EndpointAgentCommandService(EndpointCommandRepository commandRepository,
                                       EndpointCommandResultRepository resultRepository,
                                       SoftwareInventoryPayloadPolicy inventoryPayloadPolicy,
                                       InstallEvidencePayloadPolicy installEvidencePayloadPolicy,
                                       HardwareInventoryPayloadPolicy hardwareInventoryPayloadPolicy,
                                       DeviceHealthPayloadPolicy deviceHealthPayloadPolicy,
                                       OutdatedSoftwarePayloadPolicy outdatedSoftwarePayloadPolicy,
                                       HotfixPosturePayloadPolicy hotfixPosturePayloadPolicy,
                                       com.example.endpointadmin.security.DiagnosticsPayloadPolicy diagnosticsPayloadPolicy,
                                       com.example.endpointadmin.security.ServicesPayloadPolicy servicesPayloadPolicy,
                                       com.example.endpointadmin.security.StartupExposurePayloadPolicy startupExposurePayloadPolicy,
                                       com.example.endpointadmin.security.AppControlPayloadPolicy appControlPayloadPolicy,
                                       SecurityNetworkPayloadPolicy securityNetworkPayloadPolicy,
                                       com.example.endpointadmin.security.BackupDryRunManifestPayloadPolicy backupDryRunManifestPayloadPolicy,
                                       EndpointSoftwareInventoryService softwareInventoryService,
                                       EndpointHardwareInventoryService hardwareInventoryService,
                                       EndpointDeviceHealthService deviceHealthService,
                                       EndpointOutdatedSoftwareService outdatedSoftwareService,
                                       EndpointHotfixPostureService hotfixPostureService,
                                       EndpointDiagnosticsService diagnosticsService,
                                       EndpointServicesService servicesService,
                                       EndpointStartupExposureService startupExposureService,
                                       EndpointAppControlService appControlService,
                                       EndpointInstallAuditService installAuditService,
                                       UninstallEvidencePayloadPolicy uninstallEvidencePayloadPolicy,
                                       EndpointUninstallAuditService uninstallAuditService,
                                       EndpointCommandSecretService commandSecretService,
                                       EndpointAuditService auditService,
                                       AuditChainLock auditChainLock,
                                       EndpointCommandApprovalRepository approvalRepository,
                                       EndpointUninstallRequestRepository uninstallRequestRepository,
                                       EndpointBackupDryrunRequestRepository dryrunRequestRepository,
                                       org.springframework.context.ApplicationEventPublisher eventPublisher,
                                       EndpointAgentCommandMetrics commandMetrics,
                                       Clock clock,
                                       @Value("${endpoint-admin.commands.claim-ttl-seconds:300}") long claimTtlSeconds) {
        this.commandRepository = commandRepository;
        this.resultRepository = resultRepository;
        this.inventoryPayloadPolicy = inventoryPayloadPolicy;
        this.installEvidencePayloadPolicy = installEvidencePayloadPolicy;
        this.hardwareInventoryPayloadPolicy = hardwareInventoryPayloadPolicy;
        this.deviceHealthPayloadPolicy = deviceHealthPayloadPolicy;
        this.outdatedSoftwarePayloadPolicy = outdatedSoftwarePayloadPolicy;
        this.hotfixPosturePayloadPolicy = hotfixPosturePayloadPolicy;
        this.diagnosticsPayloadPolicy = diagnosticsPayloadPolicy;
        this.servicesPayloadPolicy = servicesPayloadPolicy;
        this.startupExposurePayloadPolicy = startupExposurePayloadPolicy;
        this.appControlPayloadPolicy = appControlPayloadPolicy;
        this.securityNetworkPayloadPolicy = securityNetworkPayloadPolicy;
        this.backupDryRunManifestPayloadPolicy = backupDryRunManifestPayloadPolicy;
        this.softwareInventoryService = softwareInventoryService;
        this.hardwareInventoryService = hardwareInventoryService;
        this.deviceHealthService = deviceHealthService;
        this.outdatedSoftwareService = outdatedSoftwareService;
        this.hotfixPostureService = hotfixPostureService;
        this.diagnosticsService = diagnosticsService;
        this.servicesService = servicesService;
        this.startupExposureService = startupExposureService;
        this.appControlService = appControlService;
        this.installAuditService = installAuditService;
        this.uninstallEvidencePayloadPolicy = uninstallEvidencePayloadPolicy;
        this.uninstallAuditService = uninstallAuditService;
        this.commandSecretService = commandSecretService;
        this.auditService = auditService;
        this.auditChainLock = auditChainLock;
        this.approvalRepository = approvalRepository;
        this.uninstallRequestRepository = uninstallRequestRepository;
        this.dryrunRequestRepository = dryrunRequestRepository;
        this.eventPublisher = eventPublisher;
        this.commandMetrics = commandMetrics;
        this.clock = clock;
        this.claimTtl = Duration.ofSeconds(Math.max(30L, claimTtlSeconds));
    }

    @Transactional
    public Optional<AgentCommandResponse> claimNext(DeviceCredentialResult principal) {
        UUID deviceId = resolveDeviceId(principal);
        Instant now = Instant.now(clock);
        var candidates = commandRepository.findClaimCandidatesForDevice(
                deviceId,
                DeviceStatus.ONLINE,
                CommandStatus.QUEUED,
                CommandStatus.DELIVERED,
                now,
                PageRequest.of(0, Math.max(1, claimCandidateScanLimit))
        );
        if (candidates.isEmpty()) {
            return Optional.empty();
        }

        EndpointCommand command = null;
        for (EndpointCommand candidate : candidates) {
            if (installThrottleSaturated(candidate, now)) {
                continue;
            }
            command = candidate;
            break;
        }
        if (command == null) {
            return Optional.empty();
        }

        String claimId = UUID.randomUUID().toString();
        Instant claimExpiresAt = now.plus(claimTtl);
        CommandStatus previousStatus = command.getStatus();
        String previousClaimId = trimToNull(command.getLockedBy());
        command.setStatus(CommandStatus.DELIVERED);
        command.setLockedBy(claimId);
        command.setLockedUntil(claimExpiresAt);
        command.setAttemptCount(safeInt(command.getAttemptCount()) + 1);
        if (command.getDeliveredAt() == null) {
            command.setDeliveredAt(now);
        }
        commandRepository.saveAndFlush(command);

        AgentCommandResponse response = toResponse(command, claimId, claimExpiresAt);
        // AUDIT-002: the claim is handed out here; the agent's receipt is only
        // known once a result comes back under this claim id.
        recordAgentExchange(command, "ENDPOINT_COMMAND_CLAIM_ISSUED", "ISSUE_COMMAND_CLAIM",
                CommandReceiptEvidence.forClaim(command, partiesOf(command), claimId, previousClaimId, claimExpiresAt),
                previousStatus);
        return Optional.of(response);
    }

    private boolean installThrottleSaturated(EndpointCommand candidate, Instant now) {
        if (candidate.getCommandType() != CommandType.INSTALL_SOFTWARE) {
            return false;
        }
        int maxConcurrent = Math.max(1, installMaxConcurrent);
        long activeInstalls = commandRepository
                .countByTenantIdAndCommandTypeAndStatusInAndLockedUntilAfter(
                        candidate.getTenantId(),
                        CommandType.INSTALL_SOFTWARE,
                        ACTIVE_INSTALL_CLAIM_STATUSES,
                        now);
        return activeInstalls >= maxConcurrent;
    }

    @Transactional(noRollbackFor = ResultSubmissionRejectedException.class)
    public void submitResult(DeviceCredentialResult principal,
                             UUID commandId,
                             AgentCommandResultRequest request) {
        UUID deviceId = resolveDeviceId(principal);
        // AUDIT-002: a refused result is now audited too, and every audited result
        // references the device after it locked the command. A decommission holds the
        // device and then wants the command, so the device reference comes first.
        auditChainLock.lockDeviceReference(deviceId);
        EndpointCommand command = commandRepository.findByIdAndDeviceIdForUpdate(commandId, deviceId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Endpoint command not found."));

        if (resultRepository.findByCommand_Id(command.getId()).isPresent()) {
            return;
        }
        validateResultSubmission(command, request);

        // BE-020I + BE-022 (Codex 019e6ab2 iter-2 acceptance #5,
        // Codex 019e7007 iter-3/4 must-fix): fail-closed PII /
        // sensitive-field check on the agent payload BEFORE the
        // result row is persisted. Order matters:
        //   1. BE-022 hardware sanitizer (mutating) — strips BIOS /
        //      disk / serial / user-path / SID / machine-GUID from
        //      the hardware sub-tree; fail-closed rejects token /
        //      password / JWT / bearer. Returns a sanitized
        //      effectiveDetails.
        //   2. BE-020I software validator (validate-only, no
        //      mutation) — runs on the sanitized effectiveDetails
        //      so its user-path / SID / GUID rejection does not
        //      fire on hardware facts that the hardware sanitizer
        //      legitimately captures (in redacted form).
        // Any forbidden key (licenseKey/productKey/uninstallString/
        // userProfile/sid/bearer/jwt/token/password) or value (raw
        // MSI GUID, C:\Users\... path, Windows SID literal) aborts
        // the result submit with 400 and rolls back the transaction
        // so neither endpoint_command_results nor the inventory
        // tables persist anything.
        Map<String, Object> effectiveDetails = request.details();
        if (command.getCommandType() == CommandType.RENEW_TPM_CERTIFICATE) {
            try {
                validateTpmRenewalResult(command, request, nowForResultValidation());
            } catch (IllegalArgumentException ex) {
                markResultRejected(command, request, ex.getMessage());
                throw new ResultSubmissionRejectedException(ex.getMessage());
            }
        }
        if (command.getCommandType() == CommandType.COLLECT_INVENTORY
                && request.details() != null) {
            try {
                // 1. Hardware sanitizer (mutating) on the raw details.
                effectiveDetails = hardwareInventoryPayloadPolicy.sanitize(request.details());
                // 2. Device-health validator/sanitizer (AG-033). Runs on
                //    the hardware-sanitized form and validates the
                //    details.inventory.deviceHealth block against the
                //    contract redaction boundary (driveLetter-only disks,
                //    sourceUsed enum, schemaVersion=1, no secret values).
                //    A fail-closed reject (out-of-shape disk key, forbidden
                //    secret) aborts the result submit with 400 and rolls
                //    back the transaction so neither endpoint_command_results
                //    nor the device-health tables persist anything.
                effectiveDetails = deviceHealthPayloadPolicy.sanitize(effectiveDetails);
                // 3. Outdated-software validator/sanitizer (AG-036). Runs on
                //    the device-health-sanitized form and validates the
                //    details.inventory.outdatedSoftware block against the
                //    contract redaction boundary (per-package keys EXACTLY
                //    {packageId, installedVersion, availableVersion},
                //    sourceUsed enum {winget,none}, maxUpgrade=512,
                //    schemaVersion=1, no secret values). A fail-closed reject
                //    (off-contract package key, forbidden secret) aborts the
                //    result submit with 400 and rolls back the transaction so
                //    neither endpoint_command_results nor the outdated-software
                //    tables persist anything.
                effectiveDetails = outdatedSoftwarePayloadPolicy.sanitize(effectiveDetails);
                // 4. Hotfix-posture validator/sanitizer (AG-037). Runs on the
                //    outdated-software-sanitized form and validates the
                //    details.inventory.hotfixPosture block against the
                //    contract redaction boundary (strict allowlist
                //    projection, schemaVersion=1, KbId regex
                //    {@code ^KB[0-9]{4,10}$}, count invariants
                //    [installedTruncated/pendingTruncated semantics +
                //    sum(pendingByCategory.count) == pendingTotalCount],
                //    agent-health typed enums [ServiceState 4-state +
                //    notificationLevel ~ '^[0-9]{1,4}$'], no secret
                //    values, no forbidden MS-update fields
                //    [productCode/msiGuid/title/installClient/etc.]). A
                //    fail-closed reject (off-contract key, forbidden
                //    secret, malformed KbId, broken count invariant)
                //    aborts the result submit with 400 and rolls back
                //    the transaction so neither endpoint_command_results
                //    nor the hotfix-posture tables persist anything.
                effectiveDetails = hotfixPosturePayloadPolicy.sanitize(effectiveDetails);
                // 4b. Diagnostics validator/sanitizer (AG-038-be). Runs after
                //    hotfix-posture sanitize on the sanitized form and
                //    validates the details.inventory.diagnostics (+ redundant
                //    top-level details.diagnostics) sub-tree against the
                //    contract redaction boundary. Codex 019e82d7 iter-3 P1
                //    #1 absorb: closes the type-confusion bypass where a
                //    non-Map diagnostics value would skip AG-038 policy and
                //    let the generic software policy miss the forbidden keys
                //    (apiURL, host, credentialId, token, ...) the AG-038
                //    contract guards against. A present-but-non-Map block or
                //    any policy breach aborts the result submit with 400 and
                //    rolls back the transaction so neither
                //    endpoint_command_results nor the diagnostics tables
                //    persist anything.
                effectiveDetails = diagnosticsPayloadPolicy.sanitize(effectiveDetails);
                // 4c. Services validator/sanitizer (AG-039-be). Runs after
                //    diagnostics sanitize on the sanitized form and validates
                //    the details.inventory.services sub-tree against the
                //    contract redaction boundary. Codex 019e836c 3-iter
                //    AGREE chain: strict-allowlist + exact-six invariant +
                //    canonical-order validate-then-sort + value-level
                //    denylist + type-confusion REJECT.
                effectiveDetails = servicesPayloadPolicy.sanitize(effectiveDetails);
                // 4d. Startup-exposure validator/sanitizer (AG-040-be). Runs
                //    after services sanitize on the sanitized form and
                //    validates the details.inventory.startupExposure
                //    sub-tree against the contract redaction boundary.
                //    Codex 019e8387 plan iter-1 AGREE: strict-allowlist +
                //    10-anchor Location enum + name full-path denylist +
                //    SUMMARY_VALUE_DENYLIST_RE reuse + type-confusion
                //    REJECT.
                effectiveDetails = startupExposurePayloadPolicy.sanitize(effectiveDetails);
                // 4e. App-control validator/sanitizer (AG-041-be). Runs
                //    after startup-exposure sanitize on the sanitized form
                //    and validates the details.inventory.appControl
                //    sub-tree against the contract redaction boundary.
                //    Codex 019e840e plan iter-2 AGREE: 20-key stable wire
                //    shape (required probeErrors empty-list-never-null)
                //    + WDAC/AppLocker enum allowlists + EndpointService
                //    Wire enums superset for AppIDSvc + null-preserving
                //    canonical hash + probeComplete implication.
                effectiveDetails = appControlPayloadPolicy.sanitize(effectiveDetails);
                // 4f. Structured security/network block validator (#527
                // EDR_NETWORK residual). This block is the ONLY backend-
                // accepted automatic source for EDR_NETWORK queue evidence:
                // strict allowlist, redacted destination/process/rule markers,
                // no raw IP/host/process path/token, and no generic timeout
                // inference. A present-but-invalid block fails the result
                // submit before endpoint_command_results can persist it.
                effectiveDetails = securityNetworkPayloadPolicy.sanitize(effectiveDetails);
                // 5. Software validator (validate-only) on the sanitized form.
                inventoryPayloadPolicy.validate(effectiveDetails);
            } catch (IllegalArgumentException ex) {
                markResultRejected(command, request, ex.getMessage());
                throw new ResultSubmissionRejectedException(ex.getMessage());
            }
        }

        // BE-021 (Codex 019e6dfb iter-3 P0-2): for INSTALL_SOFTWARE
        // terminal results, the double-redact pass runs BEFORE the
        // result row is built so the raw agent payload never reaches
        // either endpoint_command_results.result_payload.details or
        // endpoint_install_audit.redacted_payload. A forbidden key or
        // value still throws 400, but the command row records a bounded
        // terminal failure for operator visibility.
        if (command.getCommandType() == CommandType.INSTALL_SOFTWARE
                && request.details() != null) {
            try {
                installEvidencePayloadPolicy.validate(request.details());
            } catch (IllegalArgumentException ex) {
                markResultRejected(command, request, ex.getMessage());
                throw new ResultSubmissionRejectedException(ex.getMessage());
            }
            effectiveDetails = installEvidencePayloadPolicy.redact(request.details());
        }

        // AG-028 Phase 2B (Codex 019e8de2 iter-2 absorb): mirror for
        // UNINSTALL_SOFTWARE. The agent's destructive-side terminal-result
        // payload goes through the same validate-then-redact pass so the
        // raw payload never reaches endpoint_command_results.result_payload
        // .details or endpoint_uninstall_audit.redacted_payload. A forbidden
        // key/value still throws 400, but the command row records a bounded
        // terminal failure for operator visibility.
        if (command.getCommandType() == CommandType.UNINSTALL_SOFTWARE
                && request.details() != null) {
            try {
                uninstallEvidencePayloadPolicy.validate(request.details());
            } catch (IllegalArgumentException ex) {
                markResultRejected(command, request, ex.getMessage());
                throw new ResultSubmissionRejectedException(ex.getMessage());
            }
            effectiveDetails = uninstallEvidencePayloadPolicy.redact(request.details());
        }

        // Faz 22.8A (#117) — COLLECT_BACKUP_DRYRUN server-side MIRROR validator
        // (contract §5). The agent's metadata-only manifest is re-validated
        // against the same contract (path-free, bounded enums, DC-EA-RED
        // denied-aggregate, aggregate invariants, device/tenant binding) so a
        // buggy or compromised agent cannot persist a manifest that breaks the
        // privacy boundary. The validator NEVER reads content (there is none in
        // the manifest); a violation throws a path-free IllegalArgumentException
        // → 400 + bounded command error, mirroring the INSTALL/UNINSTALL flow.
        // Codex 019ec2e6 P0#3: validate EVEN when details is null — a
        // COLLECT_BACKUP_DRYRUN result MUST carry the manifest, so null details
        // is a fail-closed reject (the policy enforces it), not a silent skip.
        if (command.getCommandType() == CommandType.COLLECT_BACKUP_DRYRUN) {
            try {
                backupDryRunManifestPayloadPolicy.validate(
                        request.details(),
                        request.summary(),
                        request.errorCode(),
                        request.errorMessage(),
                        command.getDevice().getId().toString(),
                        String.valueOf(command.getTenantId()));
            } catch (IllegalArgumentException ex) {
                markResultRejected(command, request, ex.getMessage());
                throw new ResultSubmissionRejectedException(ex.getMessage());
            }
        }

        Instant now = Instant.now(clock);
        CommandStatus previousStatus = command.getStatus();
        EndpointCommandResult result = new EndpointCommandResult();
        result.setTenantId(command.getTenantId());
        result.setCommand(command);
        result.setDevice(command.getDevice());
        result.setResultStatus(request.status());
        result.setResultPayload(buildResultPayload(request, effectiveDetails));
        result.setErrorCode(trimToNull(request.errorCode()));
        result.setErrorMessage(trimToNull(request.errorMessage()));
        result.setExitCode(request.exitCode());
        result.setReportedAt(now);

        if (request.startedAt() != null) {
            command.setStartedAt(request.startedAt());
        } else if (command.getStartedAt() == null) {
            command.setStartedAt(now);
        }
        command.setCompletedAt(request.finishedAt() == null ? now : request.finishedAt());
        command.setStatus(toCommandStatus(request.status()));
        command.setLastError(resolveLastError(request));
        command.setLockedBy(null);
        command.setLockedUntil(null);

        commandRepository.saveAndFlush(command);
        resultRepository.saveAndFlush(result);

        // Faz 22.5 #527 §9.2: a terminal NON-success result is an auto-ingest
        // candidate for the rollout failed-device queue. Publish within this
        // transaction; the AFTER_COMMIT listener classifies + seeds advisorily
        // (its own transaction, exceptions swallowed) so it never affects this
        // result submission. Success results are not candidates.
        if (request.status() != CommandResultStatus.SUCCEEDED) {
            eventPublisher.publishEvent(
                    new com.example.endpointadmin.service.rolloutfailure.CommandResultFailedEvent(
                            command.getTenantId(), command.getDevice().getId(),
                            result.getId(), command.getCommandType()));
        }

        // BE-020I + BE-022: only ingest inventory on a SUCCEEDED
        // COLLECT_INVENTORY result. Both ingest paths receive the
        // sanitized `effectiveDetails` (NOT raw `request.details()`)
        // so the result row, the software inventory snapshot, and
        // the hardware inventory snapshot all reference the same
        // redacted payload (Codex 019e7007 iter-3 must-fix). Same
        // transaction — an ingest failure rolls back the command
        // result + status flips above.
        if (command.getCommandType() == CommandType.COLLECT_INVENTORY
                && request.status() == CommandResultStatus.SUCCEEDED
                && effectiveDetails != null
                && command.getDevice() != null) {
            try {
                softwareInventoryService.ingest(
                        command.getDevice(), command, result, effectiveDetails);
            } catch (IllegalArgumentException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        ex.getMessage());
            }
            if (EndpointHardwareInventoryService.hasHardwareBlock(effectiveDetails)) {
                try {
                    hardwareInventoryService.ingest(
                            command.getDevice(), command, result, effectiveDetails);
                } catch (IllegalArgumentException ex) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            ex.getMessage());
                }
            }
            // AG-033 device-health ingest — same transaction, same
            // sanitized effectiveDetails. Only runs when the sanitized
            // payload actually carries a details.inventory.deviceHealth
            // block (nullable; absent for lightweight heartbeat collects).
            if (EndpointDeviceHealthService.hasDeviceHealthBlock(effectiveDetails)) {
                try {
                    deviceHealthService.ingest(
                            command.getDevice(), command, result, effectiveDetails);
                } catch (IllegalArgumentException ex) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            ex.getMessage());
                }
            }
            // AG-036 outdated-software ingest — same transaction, same
            // sanitized effectiveDetails. Only runs when the sanitized payload
            // actually carries a details.inventory.outdatedSoftware block
            // (nullable; absent for heartbeat / lightweight collects).
            if (EndpointOutdatedSoftwareService.hasOutdatedSoftwareBlock(effectiveDetails)) {
                try {
                    outdatedSoftwareService.ingest(
                            command.getDevice(), command, result, effectiveDetails);
                } catch (IllegalArgumentException ex) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            ex.getMessage());
                }
            }
            // AG-037 hotfix-posture ingest — same transaction, same
            // sanitized effectiveDetails. Only runs when the sanitized
            // payload actually carries a details.inventory.hotfixPosture
            // block (opt-in; absent unless backend requested
            // includeHotfixPosture=true). Dual idempotency (Codex
            // 019e81fe iter-3 P1.1 + iter-4): targetless ON CONFLICT
            // DO NOTHING + sequential winner lookup races both
            // source_command_result_id and (tenant, device, hash)
            // UNIQUEs transaction-cleanly. NO exception swallow — any
            // policy-bypass IllegalStateException rolls full tx back.
            if (EndpointHotfixPostureService.hasHotfixPostureBlock(effectiveDetails)) {
                try {
                    hotfixPostureService.ingest(
                            command.getDevice(), command, result, effectiveDetails);
                } catch (IllegalArgumentException ex) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            ex.getMessage());
                }
            }
            // AG-038-be agent self-diagnostics ingest — same transaction,
            // same sanitized effectiveDetails. Only runs when the
            // sanitized payload actually carries a
            // details.inventory.diagnostics block (opt-in; absent unless
            // backend requested includeDiagnostics=true). Dual idempotency
            // (Codex 019e82d7 iter-2): targetless ON CONFLICT DO NOTHING +
            // sequential winner lookup races both source_command_result_id
            // and (tenant, device, hash) UNIQUEs transaction-cleanly. NO
            // exception swallow — any policy-bypass IllegalStateException
            // rolls full tx back.
            if (EndpointDiagnosticsService.hasDiagnosticsBlock(effectiveDetails)) {
                try {
                    diagnosticsService.ingest(
                            command.getDevice(), command, result, effectiveDetails);
                } catch (IllegalArgumentException ex) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            ex.getMessage());
                }
            }
            // AG-039-be services inventory ingest — same transaction,
            // same sanitized effectiveDetails. Only runs when the
            // sanitized payload carries a details.inventory.services
            // block (opt-in; absent unless backend requested
            // includeServices=true).
            if (EndpointServicesService.hasServicesBlock(effectiveDetails)) {
                try {
                    servicesService.ingest(
                            command.getDevice(), command, result, effectiveDetails);
                } catch (IllegalArgumentException ex) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            ex.getMessage());
                }
            }
            // AG-040-be startup-exposure ingest — same transaction,
            // same sanitized effectiveDetails. Only runs when the
            // sanitized payload carries a details.inventory.startupExposure
            // block (opt-in; absent unless backend requested
            // includeStartupExposure=true).
            if (EndpointStartupExposureService.hasStartupExposureBlock(effectiveDetails)) {
                try {
                    startupExposureService.ingest(
                            command.getDevice(), command, result, effectiveDetails);
                } catch (IllegalArgumentException ex) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            ex.getMessage());
                }
            }
            // AG-041-be Application Control (WDAC + AppLocker) ingest —
            // same transaction, same sanitized effectiveDetails. Only runs
            // when the sanitized payload carries a details.inventory.appControl
            // block (opt-in; absent unless backend requested
            // includeAppControl=true).
            if (EndpointAppControlService.hasAppControlBlock(effectiveDetails)) {
                try {
                    appControlService.ingest(
                            command.getDevice(), command, result, effectiveDetails);
                } catch (IllegalArgumentException ex) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            ex.getMessage());
                }
            }
            if (SecurityNetworkPayloadPolicy.hasSecurityNetworkBlock(effectiveDetails)) {
                eventPublisher.publishEvent(
                        new com.example.endpointadmin.service.rolloutfailure.SecurityNetworkBlockSubmittedEvent(
                                command.getTenantId(), command.getDevice().getId(), result.getId()));
            }
        }

        // BE-021 (Codex 019e6dfb iter-3 P0-3): write the install audit
        // row in the SAME transaction as the result row so a failed
        // audit insert rolls back the result too. The compliance
        // re-evaluation trigger is published as an ApplicationEvent and
        // fires on AFTER_COMMIT (ComplianceInstallAuditEventListener).
        if (command.getCommandType() == CommandType.INSTALL_SOFTWARE
                && isTerminalResult(request.status())) {
            installAuditService.recordInstallResult(
                    command, result, request, effectiveDetails, now);
        }

        // AG-028 Phase 2B (Codex 019e8de2 iter-2 absorb): write the
        // uninstall audit row + finalise EndpointUninstallRequest.state →
        // TERMINAL in the SAME transaction so a failed audit insert (e.g.
        // V32 result_status CHECK violation or appendonly-trigger fire)
        // rolls back both the result row and the state transition.
        if (command.getCommandType() == CommandType.UNINSTALL_SOFTWARE
                && isTerminalResult(request.status())) {
            uninstallAuditService.recordUninstallResult(
                    command, result, request, effectiveDetails, now);
        }

        // AUDIT-002: install and uninstall already chain their own result event
        // above and carry the same evidence there; every other type gets one here.
        if (command.getCommandType() != CommandType.INSTALL_SOFTWARE
                && command.getCommandType() != CommandType.UNINSTALL_SOFTWARE
                && isTerminalResult(request.status())) {
            recordAgentExchange(command, "ENDPOINT_COMMAND_RESULT_RECORDED", "RECORD_COMMAND_RESULT",
                    CommandReceiptEvidence.forResult(command, partiesOf(command), request.claimId(), result,
                            request.startedAt(), request.finishedAt()),
                    previousStatus);
        }

        if (isTerminalResult(request.status())) {
            commandSecretService.clearIfTerminal(command);

            // Faz 22.5 M6 (#1493): record the durably-persisted terminal
            // command result for the capacity-baseline / wave-abort metric
            // (endpoint_admin_agent_command_results_total). Deferred to
            // after-commit inside the metrics collaborator so a result whose
            // transaction later fails to commit is not counted. Reached only on
            // the success path — the idempotent duplicate re-submit returns
            // early and validation rejections throw before this point; the
            // isTerminalResult guard also keeps a future non-terminal
            // CommandResultStatus out of the counter (Codex 019ebffb).
            commandMetrics.recordResultAfterCommit(command.getCommandType(), request.status());
        }
    }

    private static boolean isTerminalResult(CommandResultStatus status) {
        return status == CommandResultStatus.SUCCEEDED
                || status == CommandResultStatus.FAILED
                || status == CommandResultStatus.PARTIAL
                || status == CommandResultStatus.UNSUPPORTED;
    }

    private void markResultRejected(EndpointCommand command,
                                    AgentCommandResultRequest request,
                                    String reason) {
        Instant now = Instant.now(clock);
        CommandStatus previousStatus = command.getStatus();
        if (request != null && request.startedAt() != null) {
            command.setStartedAt(request.startedAt());
        } else if (command.getStartedAt() == null) {
            command.setStartedAt(now);
        }
        command.setCompletedAt(request == null || request.finishedAt() == null
                ? now
                : request.finishedAt());
        command.setStatus(CommandStatus.FAILED);
        command.setLastError(boundedResultRejectError(reason));
        command.setLockedBy(null);
        command.setLockedUntil(null);
        commandRepository.saveAndFlush(command);
        recordAgentExchange(command, "ENDPOINT_COMMAND_RESULT_REJECTED", "REJECT_COMMAND_RESULT",
                CommandReceiptEvidence.forRejectedResult(command, partiesOf(command), request.claimId(),
                        request.status().name()),
                previousStatus);
        commandSecretService.clearIfTerminal(command);
    }

    /**
     * Uninstall and backup dry run are issued by whoever approved a separate
     * request, so their requester is read from that request, and only if exactly
     * one names this command. Every other command is issued by its requester.
     */
    private CommandReceiptEvidence.Parties partiesOf(EndpointCommand command) {
        UUID tenantId = command.getTenantId();
        UUID deviceId = command.getDevice().getId();
        if (command.getCommandType() == CommandType.UNINSTALL_SOFTWARE) {
            var requests = uninstallRequestRepository
                    .findByTenantIdAndDeviceIdAndCommandId(tenantId, deviceId, command.getId());
            return requests.size() == 1
                    ? CommandReceiptEvidence.Parties.ofRequest(command,
                            requests.get(0).getCreatedBy(), requests.get(0).getApprovedBy())
                    : CommandReceiptEvidence.Parties.ofRequest(command, null, null);
        }
        if (command.getCommandType() == CommandType.COLLECT_BACKUP_DRYRUN) {
            var requests = dryrunRequestRepository
                    .findByTenantIdAndDeviceIdAndCommandId(tenantId, deviceId, command.getId());
            return requests.size() == 1
                    ? CommandReceiptEvidence.Parties.ofRequest(command,
                            requests.get(0).getCreatedBy(), requests.get(0).getApprovedBy())
                    : CommandReceiptEvidence.Parties.ofRequest(command, null, null);
        }
        String approvedBy = command.getApprovalStatus() != ApprovalStatus.APPROVED ? null
                : approvalRepository.findByCommandId(command.getId())
                        .map(EndpointCommandApproval::getDecidedBySubject)
                        .orElse(null);
        return CommandReceiptEvidence.Parties.ofIssuedCommand(command, approvedBy);
    }

    /** The device is the performer; the people are in the evidence. */
    private void recordAgentExchange(EndpointCommand command,
                                     String eventType,
                                     String action,
                                     Map<String, Object> evidence,
                                     CommandStatus previousStatus) {
        auditService.record(
                command.getTenantId(),
                command.getDevice(),
                command,
                eventType,
                action,
                command.getDevice().getId().toString(),
                command.getIdempotencyKey(),
                evidence,
                Map.of("status", previousStatus.name()),
                Map.of("status", command.getStatus().name()));
    }

    private String boundedResultRejectError(String reason) {
        String message = trimToNull(reason);
        if (message == null) {
            message = "Command result rejected by backend validation.";
        }
        message = message.replaceAll("[\\r\\n\\t]+", " ");
        message = message.replaceAll("(?i)bearer\\s+[^\\s,;)]*", "bearer <redacted>");
        message = message.replaceAll("(?i)(token|secret|password|jwt)=?[^\\s,;)]*", "$1=<redacted>");
        message = message.replaceAll("https?://\\S+", "<url-redacted>");
        message = message.replaceAll("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b", "<ip-redacted>");
        message = message.replaceAll("(?i)[A-Z]:\\\\Users\\\\[^\\\\\\s]+", "<user-path-redacted>");
        String prefixed = "RESULT_REJECTED: " + message.trim();
        return prefixed.length() <= 512 ? prefixed : prefixed.substring(0, 512);
    }

    private void validateResultSubmission(EndpointCommand command, AgentCommandResultRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Command result request is required.");
        }
        if (isFinal(command.getStatus()) || command.getStatus() == CommandStatus.CANCELLED
                || command.getStatus() == CommandStatus.EXPIRED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Endpoint command is not accepting results.");
        }
        if (trimToNull(command.getLockedBy()) == null || !command.getLockedBy().equals(request.claimId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Command claim is not valid.");
        }
        if (request.attemptNumber() != null && request.attemptNumber() != safeInt(command.getAttemptCount())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Command attempt number is not current.");
        }
    }

    private void validateTpmRenewalResult(EndpointCommand command,
                                         AgentCommandResultRequest request,
                                         Instant now) {
        if (request.status() == CommandResultStatus.PARTIAL) {
            throw new IllegalArgumentException("TPM renewal does not accept PARTIAL results.");
        }
        if (request.status() != CommandResultStatus.SUCCEEDED) {
            if (request.details() != null && !request.details().isEmpty()) {
                throw new IllegalArgumentException("Failed TPM renewal result must not contain details.");
            }
            String errorCode = trimToNull(request.errorCode());
            if (errorCode == null || !TPM_RENEWAL_ERROR_CODE_PATTERN.matcher(errorCode).matches()) {
                throw new IllegalArgumentException("Failed TPM renewal result requires a bounded error code.");
            }
            return;
        }

        if (!"RENEW_TPM_CERTIFICATE succeeded".equals(trimToNull(request.summary()))
                || trimToNull(request.errorCode()) != null
                || trimToNull(request.errorMessage()) != null
                || (request.exitCode() != null && request.exitCode() != 0)) {
            throw new IllegalArgumentException("Successful TPM renewal result has inconsistent terminal fields.");
        }
        if (request.details() == null || !request.details().keySet().equals(Set.of("tpmRenewal"))) {
            throw new IllegalArgumentException("Successful TPM renewal result requires exact tpmRenewal details.");
        }
        Object renewalValue = request.details().get("tpmRenewal");
        if (!(renewalValue instanceof Map<?, ?> renewal)
                || !renewal.keySet().equals(TPM_RENEWAL_RESULT_FIELDS)) {
            throw new IllegalArgumentException("TPM renewal certificate evidence has an invalid shape.");
        }

        String enrollmentId = strictString(renewal.get("enrollmentId"), "enrollmentId");
        String expectedEnrollmentId = strictString(
                command.getPayload() == null ? null : command.getPayload().get("enrollmentId"),
                "command enrollmentId");
        try {
            UUID.fromString(enrollmentId);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("TPM renewal enrollmentId is not a UUID.");
        }
        if (!expectedEnrollmentId.equals(enrollmentId)) {
            throw new IllegalArgumentException("TPM renewal enrollmentId does not match the command.");
        }

        String certificateSha256 = strictString(
                renewal.get("certificateSha256"), "certificateSha256");
        if (!SHA256_PATTERN.matcher(certificateSha256).matches()) {
            throw new IllegalArgumentException("TPM renewal certificateSha256 is invalid.");
        }
        Instant renewedAt = strictInstant(renewal.get("renewedAt"), "renewedAt");
        Instant certificateNotAfter = strictInstant(
                renewal.get("certificateNotAfter"), "certificateNotAfter");
        if (renewedAt.isAfter(now.plus(Duration.ofMinutes(5)))
                || certificateNotAfter.isAfter(now.plus(Duration.ofDays(397)))
                || !certificateNotAfter.isAfter(renewedAt)
                || !certificateNotAfter.isAfter(now)) {
            throw new IllegalArgumentException("TPM renewal certificate timestamps are invalid.");
        }
    }

    private Instant nowForResultValidation() {
        return Instant.now(clock);
    }

    private static String strictString(Object value, String field) {
        if (!(value instanceof String stringValue) || stringValue.isBlank()) {
            throw new IllegalArgumentException("TPM renewal " + field + " is required.");
        }
        return stringValue.trim();
    }

    private static Instant strictInstant(Object value, String field) {
        String stringValue = strictString(value, field);
        try {
            return Instant.parse(stringValue);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("TPM renewal " + field + " is not an ISO-8601 instant.");
        }
    }

    private AgentCommandResponse toResponse(EndpointCommand command, String claimId, Instant claimExpiresAt) {
        Map<String, Object> payload = commandSecretService.payloadForAgentClaim(
                command, command.getPayload(), claimId);
        return new AgentCommandResponse(
                command.getId(),
                claimId,
                safeInt(command.getAttemptCount()),
                command.getCommandType(),
                command.getIssuedBySubject(),
                reason(payload),
                payload,
                claimExpiresAt
        );
    }

    private String reason(Map<String, Object> payload) {
        if (payload == null) {
            return null;
        }
        Object value = payload.get("reason");
        return value instanceof String stringValue ? trimToNull(stringValue) : null;
    }

    private Map<String, Object> buildResultPayload(AgentCommandResultRequest request,
                                                   Map<String, Object> effectiveDetails) {
        Map<String, Object> payload = new LinkedHashMap<>();
        putIfPresent(payload, "summary", request.summary());
        if (effectiveDetails != null) {
            payload.put("details", effectiveDetails);
        }
        putIfPresent(payload, "claimId", request.claimId());
        if (request.attemptNumber() != null) {
            payload.put("attemptNumber", request.attemptNumber());
        }
        if (request.startedAt() != null) {
            payload.put("startedAt", request.startedAt());
        }
        if (request.finishedAt() != null) {
            payload.put("finishedAt", request.finishedAt());
        }
        return payload;
    }

    private CommandStatus toCommandStatus(CommandResultStatus resultStatus) {
        return resultStatus == CommandResultStatus.SUCCEEDED
                ? CommandStatus.SUCCEEDED
                : CommandStatus.FAILED;
    }

    private String resolveLastError(AgentCommandResultRequest request) {
        if (request.status() == CommandResultStatus.SUCCEEDED) {
            return null;
        }
        String errorMessage = trimToNull(request.errorMessage());
        if (errorMessage != null) {
            return errorMessage;
        }
        String summary = trimToNull(request.summary());
        return summary == null ? request.status().name() : summary;
    }

    private boolean isFinal(CommandStatus status) {
        return status == CommandStatus.SUCCEEDED || status == CommandStatus.FAILED;
    }

    private UUID resolveDeviceId(DeviceCredentialResult principal) {
        if (principal == null || trimToNull(principal.deviceId()) == null) {
            throw new DeviceCredentialException("DEVICE_AUTH_REQUIRED", "Device authentication is required.");
        }
        try {
            return UUID.fromString(principal.deviceId());
        } catch (IllegalArgumentException ex) {
            throw new DeviceCredentialException("DEVICE_AUTH_INVALID", "Device authentication is invalid.");
        }
    }

    private int safeInt(Integer value) {
        return value == null ? 0 : value;
    }

    private void putIfPresent(Map<String, Object> payload, String key, String value) {
        String trimmed = trimToNull(value);
        if (trimmed != null) {
            payload.put(key, trimmed);
        }
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static final class ResultSubmissionRejectedException extends ResponseStatusException {
        private ResultSubmissionRejectedException(String reason) {
            super(HttpStatus.BAD_REQUEST, reason);
        }
    }
}
