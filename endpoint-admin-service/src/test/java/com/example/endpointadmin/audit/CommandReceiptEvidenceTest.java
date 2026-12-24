package com.example.endpointadmin.audit;

import com.example.endpointadmin.model.CommandResultStatus;
import com.example.endpointadmin.model.EndpointCommand;
import com.example.endpointadmin.model.EndpointCommandResult;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.example.endpointadmin.audit.CommandReceiptEvidence.resultSha256;
import static org.assertj.core.api.Assertions.assertThat;

class CommandReceiptEvidenceTest {

    @Test
    void theDigestIsStable() {
        assertThat(resultSha256(result(r -> { })))
                .isEqualTo("31bc457f36f5e9872408bcbf1f675a988886fa9d90db1b16dc33bbece2e6c7d8");
    }

    @Test
    void aValueReadBackFromJsonbHasTheSameDigest() {
        Map<String, Object> written = new LinkedHashMap<>();
        written.put("b", Arrays.asList(1.0E7, 1.0E20, -0.0, 1.50, null, true));
        written.put("a", Map.of("n", 7L));
        Map<String, Object> readBack = new LinkedHashMap<>();
        readBack.put("a", Map.of("n", 7));
        readBack.put("b", Arrays.asList(10000000, new BigInteger("100000000000000000000"), 0.0, 1.5, null, true));

        assertThat(resultSha256(result(r -> r.setResultPayload(written))))
                .isEqualTo(resultSha256(result(r -> r.setResultPayload(readBack))));
    }

    @Test
    void everyStoredFieldIsCovered() {
        String original = resultSha256(result(r -> { }));

        List<Consumer<EndpointCommandResult>> changes = List.of(
                r -> r.setResultStatus(CommandResultStatus.FAILED),
                r -> r.setErrorCode("X"),
                r -> r.setErrorMessage("x"),
                r -> r.setExitCode(1),
                r -> r.setCommand(new EndpointCommand() {
                    @Override
                    public java.util.UUID getId() {
                        return new java.util.UUID(0, 1);
                    }
                }),
                r -> r.setResultPayload(Map.of("summary", "ok", "details", Map.of("n", "1"))),
                r -> r.setResultPayload(Map.of("summary", "ok", "details", Map.of("n", 2))),
                r -> r.setResultPayload(Map.of("summary", "other", "details", Map.of("n", 1))),
                r -> r.setResultPayload(Map.of("summary", "ok")));

        assertThat(changes).allSatisfy(change ->
                assertThat(resultSha256(result(change))).isNotEqualTo(original));
        assertThat(changes.stream().map(change -> resultSha256(result(change))).distinct())
                .hasSameSizeAs(changes);
    }

    @Test
    void theAgentTimesAreLeftToTheChainedEvent() {
        Map<String, Object> payload = new LinkedHashMap<>(Map.of("summary", "ok", "details", Map.of("n", 1)));
        payload.put("startedAt", Instant.EPOCH);
        payload.put("finishedAt", 1.5);

        assertThat(resultSha256(result(r -> r.setResultPayload(payload))))
                .isEqualTo(resultSha256(result(r -> { })));
        assertThat(payload).containsKeys("startedAt", "finishedAt");
    }

    private static EndpointCommandResult result(Consumer<EndpointCommandResult> change) {
        EndpointCommandResult result = new EndpointCommandResult();
        result.setCommand(new EndpointCommand());
        result.setResultStatus(CommandResultStatus.SUCCEEDED);
        result.setResultPayload(Map.of("summary", "ok", "details", Map.of("n", 1)));
        change.accept(result);
        return result;
    }
}
