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

    /** A claim was handed out; whether the agent got it is not known. */
    public static Map<String, Object> forClaim(EndpointCommand command, String claimId,
                                               String previousClaimId, Instant claimExpiresAt) {
        Map<String, Object> evidence = base(command, claimId, NOT_CONFIRMED);
        if (previousClaimId != null) {
            evidence.put("previousClaimId", previousClaimId);
        }
        evidence.put("claimExpiresAt", claimExpiresAt.toString());
        return evidence;
    }

    /** The agent answered under its claim, but the answer was refused and is not stored. */
    public static Map<String, Object> forRejectedResult(EndpointCommand command, String claimId,
                                                        String agentResultStatus) {
        Map<String, Object> evidence = base(command, claimId, CONFIRMED_BY_RESULT);
        evidence.put("agentResultStatus", agentResultStatus);
        return evidence;
    }

    /** The agent answered under its claim and {@code result} is the stored answer. */
    public static Map<String, Object> forResult(EndpointCommand command, String claimId,
                                                EndpointCommandResult result,
                                                Instant startedAt, Instant finishedAt) {
        Map<String, Object> evidence =
                forRejectedResult(command, claimId, result.getResultStatus().name());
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
     * SHA-256 over the stored (already redacted) result row, the same whether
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

    private static Map<String, Object> base(EndpointCommand command, String claimId, String receipt) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("commandType", command.getCommandType().name());
        evidence.put("requestedBy", command.getIssuedBySubject());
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
