package com.example.endpointadmin.service;

import com.example.endpointadmin.dto.v1.agent.AgentHeartbeatRequest;
import com.example.endpointadmin.dto.v1.agent.AgentHeartbeatResponse;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.model.EndpointHeartbeat;
import com.example.endpointadmin.model.OsType;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointHeartbeatRepository;
import com.example.endpointadmin.security.DeviceCredentialException;
import com.example.endpointadmin.security.DeviceCredentialResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class EndpointHeartbeatService {

    /**
     * Default write throttle for poll liveness (gitops#2802 F2). gitops#2802 accepts the
     * fix when {@code last_seen_at} advances within one poll interval; the agent
     * polls every 30 s, so the throttle is half of that: every regular poll (even
     * with up to 15 s of jitter) advances lastSeen, while a retry storm or a burst
     * writes at most once per 15 s per device. Well under the 5 min stale TTL.
     */
    static final Duration DEFAULT_POLL_REFRESH_INTERVAL = Duration.ofSeconds(15);
    private static final List<DeviceStatus> LIVE_STATUSES =
            List.of(DeviceStatus.ONLINE, DeviceStatus.STALE, DeviceStatus.OFFLINE);

    private final EndpointDeviceRepository deviceRepository;
    private final EndpointHeartbeatRepository heartbeatRepository;
    private final Clock clock;
    private final Duration pollRefreshInterval;

    public EndpointHeartbeatService(EndpointDeviceRepository deviceRepository,
                                    EndpointHeartbeatRepository heartbeatRepository,
                                    Clock clock) {
        this(deviceRepository, heartbeatRepository, clock, DEFAULT_POLL_REFRESH_INTERVAL);
    }

    @Autowired
    public EndpointHeartbeatService(EndpointDeviceRepository deviceRepository,
                                    EndpointHeartbeatRepository heartbeatRepository,
                                    Clock clock,
                                    @Value("${endpoint-admin.device-liveness.poll-refresh-interval:PT15S}")
                                    Duration pollRefreshInterval) {
        this.deviceRepository = deviceRepository;
        this.heartbeatRepository = heartbeatRepository;
        this.clock = clock;
        // Fail-safe: a non-positive interval would write on every poll.
        this.pollRefreshInterval = (pollRefreshInterval == null || pollRefreshInterval.isNegative()
                || pollRefreshInterval.isZero()) ? DEFAULT_POLL_REFRESH_INTERVAL : pollRefreshInterval;
    }

    /**
     * platform-k8s-gitops#2802 — an authenticated command poll is proof the agent
     * is alive. Refreshes {@code lastSeenAt} (and self-heals a STALE/OFFLINE device
     * to ONLINE, as a heartbeat does) at most once per {@code pollRefreshInterval}
     * for an ONLINE device (a poll exactly one interval after the last contact writes). It records NO heartbeat row: a poll carries no
     * capabilities, so heartbeat-freshness gates keep their meaning. Decommissioned
     * and pending devices are never touched (enforced in the update itself).
     *
     * @return true when the device row was updated
     */
    @Transactional
    public boolean recordCommandPoll(DeviceCredentialResult principal) {
        UUID deviceId = resolveDeviceId(principal);
        Instant now = Instant.now(clock);
        return deviceRepository.refreshLivenessFromPoll(deviceId, now, now.minus(pollRefreshInterval),
                DeviceStatus.ONLINE, LIVE_STATUSES) > 0;
    }

    @Transactional
    public AgentHeartbeatResponse recordHeartbeat(DeviceCredentialResult principal,
                                                  AgentHeartbeatRequest request,
                                                  String remoteAddress,
                                                  String agentMode) {
        UUID deviceId = resolveDeviceId(principal);
        Instant now = Instant.now(clock);
        // gitops#2802 F1: read under a row lock so no concurrent liveness writer interleaves.
        EndpointDevice device = deviceRepository.findByIdForUpdate(deviceId)
                .orElseThrow(() -> new DeviceCredentialException(
                        "DEVICE_RE_ENROLL_REQUIRED",
                        "Device credential is stale; re-enrollment is required."));

        if (device.getStatus() == DeviceStatus.DECOMMISSIONED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Endpoint device is decommissioned.");
        }

        String agentVersion = trimToNull(request.agentVersion());
        String activeUser = request.activeUser();
        String osVersion = trimToNull(request.osVersion());
        OsType osType = request.resolvedOsType();

        device.setStatus(DeviceStatus.ONLINE);
        // gitops#2802 F1: never move lastSeenAt backwards (the clock was read before the
        // row; a poll may have recorded a newer contact in between).
        if (device.getLastSeenAt() == null || now.isAfter(device.getLastSeenAt())) {
            device.setLastSeenAt(now);
        }
        if (activeUser != null) {
            device.setActiveUser(trimToNull(activeUser));
        }
        if (agentVersion != null) {
            device.setAgentVersion(agentVersion);
        }
        if (osVersion != null) {
            device.setOsVersion(osVersion);
        }
        if (osType != null) {
            device.setOsType(osType);
        }

        EndpointHeartbeat heartbeat = new EndpointHeartbeat();
        heartbeat.setTenantId(device.getTenantId());
        heartbeat.setDevice(device);
        heartbeat.setReceivedAt(now);
        heartbeat.setAgentVersion(agentVersion);
        heartbeat.setOsVersion(osVersion);
        heartbeat.setIpAddress(truncate(trimToNull(remoteAddress), 64));
        heartbeat.setPayload(payload(request, agentMode));

        deviceRepository.saveAndFlush(device);
        heartbeatRepository.saveAndFlush(heartbeat);

        return new AgentHeartbeatResponse(true, device.getId(), device.getStatus(), now);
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

    private Map<String, Object> payload(AgentHeartbeatRequest request, String agentMode) {
        Map<String, Object> payload = new LinkedHashMap<>();
        putIfPresent(payload, "installId", request.installId());
        putIfPresent(payload, "hostname", request.hostname());
        putIfPresent(payload, "osType", request.resolvedOsType() == null ? null : request.resolvedOsType().name());
        putIfPresent(payload, "architecture", request.architecture());
        putIfPresent(payload, "state", request.state());
        putIfPresent(payload, "agentMode", agentMode);
        putIfPresent(payload, "timestamp", request.timestamp());
        payload.put("capabilities", normalizeCapabilities(request.capabilities()));
        if (request.inventory() != null) {
            payload.put("inventory", request.inventory());
        }
        if (request.localUsers() != null) {
            payload.put("localUsers", request.localUsers());
        }
        if (request.metrics() != null) {
            payload.put("metrics", request.metrics());
        }
        return payload;
    }

    private List<String> normalizeCapabilities(List<String> capabilities) {
        if (capabilities == null || capabilities.isEmpty()) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>();
        for (String capability : capabilities) {
            String value = trimToNull(capability);
            if (value != null) {
                normalized.add(value);
            }
        }
        return List.copyOf(normalized);
    }

    private void putIfPresent(Map<String, Object> payload, String key, Object value) {
        if (value instanceof String stringValue) {
            String trimmed = trimToNull(stringValue);
            if (trimmed != null) {
                payload.put(key, trimmed);
            }
            return;
        }
        if (value != null) {
            payload.put(key, value);
        }
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }
}
