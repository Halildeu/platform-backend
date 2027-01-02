package com.example.endpointadmin.audit;

import com.example.endpointadmin.model.EndpointCommand;
import com.example.endpointadmin.model.EndpointCommandResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * AUDIT-002 — the values that tie a command, the admin who asked for it, the
 * agent's receipt and the result together in the audit chain.
 *
 * <p>The agent contract has no separate "received" message. Handing a claim out
 * is only the server's side of it: the response can be lost. The first proof
 * that the agent has the command is a result that carries the current claim id
 * over the authenticated device channel. {@link #AGENT_RECEIPT} says which of
 * the two an event is. It is a server-side observation, not an agent signature.
 *
 * <p>Only strings and integers are returned, so the audit chain hashes the same
 * value before and after jsonb.
 */
public final class CommandReceiptEvidence {

    public static final String AGENT_RECEIPT = "agentReceipt";
    public static final String NOT_CONFIRMED = "NOT_CONFIRMED";
    public static final String CONFIRMED_BY_RESULT = "CONFIRMED_BY_RESULT";

    static final int RESULT_DIGEST_VERSION = 1;
    private static final String RESULT_DIGEST_DOMAIN = "endpoint-admin-command-result:v1";

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private CommandReceiptEvidence() {
    }

    /**
     * The people behind a command; the device that runs it is the event's
     * performer. A command made by approving a separate request carries the
     * approver as its issuer, so the requester has to come from that request.
     * Somebody who is not known is left out, never filled in from another role.
     */
    public record Parties(String requestedBy, String requesterSource, String approvedBy, String issuedBy) {

        static final String COMMAND_ISSUER = "COMMAND_ISSUER";
        static final String REQUEST_RECORD = "REQUEST_RECORD";
        static final String NOT_DETERMINED = "NOT_DETERMINED";

        /** What the services store when the call carried no subject; it names nobody. */
        private static final Set<String> NOBODY = Set.of("unknown-admin", "system");

        public Parties {
            requestedBy = named(requestedBy);
            requesterSource = requestedBy == null ? NOT_DETERMINED : requesterSource;
            approvedBy = named(approvedBy);
            issuedBy = named(issuedBy);
        }

        /** The issuer asked for the command itself; {@code approvedBy} is null if nobody had to approve. */
        public static Parties ofIssuedCommand(EndpointCommand command, String approvedBy) {
            return new Parties(command.getIssuedBySubject(), COMMAND_ISSUER, approvedBy,
                    command.getIssuedBySubject());
        }

        /** The command was made from a request; both are null if that request was not found. */
        public static Parties ofRequest(EndpointCommand command, String requestedBy, String approvedBy) {
            return new Parties(requestedBy, REQUEST_RECORD, approvedBy, command.getIssuedBySubject());
        }

        private void writeTo(Map<String, Object> evidence) {
            evidence.put("requesterSource", requesterSource);
            putIfKnown(evidence, "requestedBy", requestedBy);
            putIfKnown(evidence, "approvedBy", approvedBy);
            putIfKnown(evidence, "commandIssuedBy", issuedBy);
        }

        private static void putIfKnown(Map<String, Object> evidence, String key, String subject) {
            if (subject != null) {
                evidence.put(key, subject);
            }
        }

        private static String named(String subject) {
            return subject == null || subject.isBlank() || NOBODY.contains(subject) ? null : subject;
        }
    }

    /** A claim was handed out; whether the agent got it is not known. */
    public static Map<String, Object> forClaim(EndpointCommand command, Parties parties, String claimId,
                                               String previousClaimId, Instant claimExpiresAt) {
        Map<String, Object> evidence = base(command, parties, claimId, NOT_CONFIRMED);
        if (previousClaimId != null) {
            evidence.put("previousClaimId", previousClaimId);
        }
        evidence.put("claimExpiresAt", claimExpiresAt.toString());
        return evidence;
    }

    /** The agent answered under its claim, but the answer was refused and is not stored. */
    public static Map<String, Object> forRejectedResult(EndpointCommand command, Parties parties, String claimId,
                                                        String agentResultStatus) {
        Map<String, Object> evidence = base(command, parties, claimId, CONFIRMED_BY_RESULT);
        evidence.put("agentResultStatus", agentResultStatus);
        return evidence;
    }

    /** The agent answered under its claim and {@code result} is the stored answer. */
    public static Map<String, Object> forResult(EndpointCommand command, Parties parties, String claimId,
                                                EndpointCommandResult result,
                                                Instant startedAt, Instant finishedAt) {
        Map<String, Object> evidence =
                forRejectedResult(command, parties, claimId, result.getResultStatus().name());
        evidence.put("resultId", String.valueOf(result.getId()));
        evidence.put("resultSha256", resultSha256(result));
        evidence.put("resultDigestVersion", RESULT_DIGEST_VERSION);
        if (startedAt != null) {
            evidence.put("agentStartedAt", startedAt.toString());
        }
        if (finishedAt != null) {
            evidence.put("agentFinishedAt", finishedAt.toString());
        }
        return evidence;
    }

    /**
     * SHA-256 over the result row as it is stored, the same whether
     * computed before the insert or from a row read back. The two agent times
     * are left out because jsonb does not give them back exactly; they are in
     * the chained event itself.
     */
    public static String resultSha256(EndpointCommandResult result) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("commandId", String.valueOf(result.getCommand().getId()));
        content.put("resultStatus", result.getResultStatus().name());
        content.put("errorCode", result.getErrorCode());
        content.put("errorMessage", result.getErrorMessage());
        content.put("exitCode", result.getExitCode());
        Map<String, Object> payload = new LinkedHashMap<>(result.getResultPayload());
        payload.remove("startedAt");
        payload.remove("finishedAt");
        content.put("payload", payload);

        StringBuilder canonical = new StringBuilder(RESULT_DIGEST_DOMAIN).append('\n');
        append(canonical, MAPPER.valueToTree(content));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    private static Map<String, Object> base(EndpointCommand command, Parties parties, String claimId, String receipt) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("commandType", command.getCommandType().name());
        parties.writeTo(evidence);
        evidence.put("claimId", claimId);
        evidence.put("attemptNumber", command.getAttemptCount());
        evidence.put(AGENT_RECEIPT, receipt);
        return evidence;
    }

    /** Sorted keys; a number is written by value, since jsonb turns 1.0E7 into 10000000. */
    private static void append(StringBuilder out, JsonNode node) {
        if (node.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            node.fields().forEachRemaining(e -> sorted.put(e.getKey(), e.getValue()));
            out.append('{');
            sorted.forEach((key, value) -> {
                out.append(MAPPER.getNodeFactory().textNode(key)).append(':');
                append(out, value);
                out.append(',');
            });
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            node.forEach(value -> {
                append(out, value);
                out.append(',');
            });
            out.append(']');
        } else if (node.isNumber()) {
            BigDecimal number = node.isIntegralNumber()
                    ? node.decimalValue() : BigDecimal.valueOf(node.doubleValue());
            out.append(number.stripTrailingZeros().toPlainString());
        } else {
            out.append(node);
        }
    }
}
