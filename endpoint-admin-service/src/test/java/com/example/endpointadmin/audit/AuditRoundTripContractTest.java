package com.example.endpointadmin.audit;

import com.example.endpointadmin.model.EndpointAuditEvent;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BigIntegerNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.FloatNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * BE-016 — light, DB-free tests of the hash-chain v1 supported-input contract.
 *
 * <p>The v1 hash is computed over the in-memory values and verified over the values Hibernate's Jackson
 * mapper reads back from jsonb. A value is supported only if that round trip gives back the same canonical
 * text. Limits are taken from the Jackson defaults Hibernate's reader uses (no override in this service),
 * not hard-coded; the PostgreSQL behaviour itself is proven in {@code AuditIntegrityPostgresRegressionTest}.
 */
class AuditRoundTripContractTest {

    /** Same reader construction Hibernate's Jackson format mapper uses (default stream constraints). */
    private static final ObjectMapper READER = new ObjectMapper().findAndRegisterModules();
    private static final StreamReadConstraints LIMITS = StreamReadConstraints.defaults();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private static void accepted(Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put("v", value);
        assertThatCode(() -> AuditChainSupport.requireRoundTripSafeValues("metadata", m))
                .as("accepted: %s", describe(value)).doesNotThrowAnyException();
    }

    private static void refused(Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put("v", value);
        assertThatThrownBy(() -> AuditChainSupport.requireRoundTripSafeValues("metadata", m))
                .as("refused: %s", describe(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("metadata.v");
    }

    private static String describe(Object v) {
        return v == null ? "null" : v.getClass().getSimpleName();
    }

    private static EndpointAuditEvent event(Map<String, Object> metadata) {
        EndpointAuditEvent e = new EndpointAuditEvent();
        e.setId(UUID.fromString("00000000-0000-0000-0000-0000000000aa"));
        e.setTenantId(UUID.fromString("00000000-0000-0000-0000-0000000000bb"));
        e.setEventType("T");
        e.setAction("A");
        e.setMetadata(metadata);
        e.setEventHashAlg(AuditChainSupport.HASH_ALGORITHM);
        e.setEventHashVersion(AuditChainSupport.HASH_VERSION);
        e.setOccurredAt(Instant.parse("2026-12-16T00:00:00Z"));
        return e;
    }

    // ------------------------------------------------------------------ every container and node kind

    @Test
    void o1a_floatingValuesInPrimitiveArraysAndJacksonNodesAreRefused() {
        refused(new double[]{1.0E7});
        refused(new float[]{1.0E7f});
        refused(List.of(new double[]{0.5, 1.0E7}));
        refused(new Object[]{new double[]{Double.NaN}});
        refused(DoubleNode.valueOf(1.0E7));
        refused(FloatNode.valueOf(1.0E7f));
        refused(DecimalNode.valueOf(new BigDecimal("1.5")));
        ObjectNode obj = NODES.objectNode();
        obj.putArray("a").add(1).add(1.0E7);
        refused(obj);
        ArrayNode arr = NODES.arrayNode();
        arr.add(NODES.objectNode().put("x", -0.0));
        refused(arr);
    }

    @Test
    void o1a_typesWhoseSerialisationIsNotTheSameAfterTheRoundTripAreRefused() {
        refused(new BigDecimal("1.50"));                      // scale lost through the re-read Double
        refused(Instant.parse("2026-12-16T00:00:00Z"));       // not a JSON value type
        refused(Optional.of(1));
        refused(new byte[]{1, 2});
        refused(new char[]{'a'});
        refused(new Pojo("x", 1));                           // bean properties are not key-sorted like the re-read map
        refused(Map.of(1, "one"));                           // non-String keys sort differently once read back as strings
        refused(Map.of(UUID.randomUUID(), "u"));
        refused(NODES.binaryNode(new byte[]{1}));
        refused(NODES.pojoNode(new Object()));
    }

    @Test
    void o1a_valuesThatRoundTripAreStillAccepted() {
        accepted(null);
        accepted("text");
        accepted(true);
        accepted(42);
        accepted(-7L);
        accepted((short) 3);
        accepted((byte) 1);
        accepted(10_000_000);
        accepted(Long.MIN_VALUE);
        accepted(BigInteger.TWO.pow(100).negate());
        accepted(0.5);
        accepted(-9_999_999.5);
        accepted(1.0E-5);
        accepted(0.1f);
        accepted(UUID.randomUUID());
        accepted(Thread.State.RUNNABLE);
        accepted(new int[]{1, -2});
        accepted(new long[]{Long.MAX_VALUE});
        accepted(new short[]{1});
        accepted(new boolean[]{true});
        accepted(new double[]{0.5, -3.25, 9_999_999.0});
        accepted(new float[]{0.25f});
        accepted(new Object[]{"a", 1, List.of(2, 0.75)});
        accepted(Set.of("a"));
        accepted(Map.of("k", List.of(Map.of("n", 1))));
        accepted(new TreeMap<>(Map.of("b", 1, "a", 2)));
        // an object node is written in its own field order (the canonical mapper sorts Map keys, not node
        // fields), so it round-trips only when its fields are already in sorted order
        ObjectNode obj = NODES.objectNode();
        obj.putArray("arr").add(IntNode.valueOf(-3)).add(BigIntegerNode.valueOf(BigInteger.TEN.pow(50)));
        obj.put("b", true).put("d", 0.5).put("i", 1).put("s", "x").putNull("z");
        accepted(obj);
    }

    @Test
    void o1a_anObjectNodeWhoseFieldsAreNotInSortedOrderIsRefused() throws Exception {
        ObjectNode unsorted = NODES.objectNode();
        unsorted.put("s", "x").put("i", 1);
        refused(unsorted);
        ObjectNode nested = NODES.objectNode();
        nested.set("a", NODES.objectNode().put("z", 1).put("y", 2));
        refused(nested);
        refused(List.of(NODES.arrayNode().add(unsorted)));
        // why: the re-read map is key-sorted by the canonical mapper, the in-memory node was not
        Map<String, Object> m = new HashMap<>();
        m.put("v", unsorted);
        @SuppressWarnings("unchecked")
        Map<String, Object> reread = READER.readValue(READER.writeValueAsString(m), Map.class);
        assertThat(AuditChainSupport.canonicalPayload(event(reread)))
                .isNotEqualTo(AuditChainSupport.canonicalPayload(event(m)));
    }

    @Test
    void o1a_nonStringMapKeysWouldBreakTheCanonicalOrder() throws Exception {
        // Why non-String keys are refused: the canonical mapper sorts Integer keys numerically (2, 10),
        // the re-read map has String keys sorted lexicographically ("10", "2").
        Map<Object, Object> numeric = new LinkedHashMap<>();
        numeric.put(2, "two");
        numeric.put(10, "ten");
        Map<String, Object> m = new HashMap<>();
        m.put("v", numeric);
        String written = AuditChainSupport.canonicalPayload(event(m));
        @SuppressWarnings("unchecked")
        Map<String, Object> reread = READER.readValue(READER.writeValueAsString(m), Map.class);
        assertThat(AuditChainSupport.canonicalPayload(event(reread))).isNotEqualTo(written);
    }

    // ------------------------------------------------------------------ the JSON a value really writes

    /** The canonical text of an event whose metadata is {@code m}, before and after a jsonb-like re-read. */
    private static String rereadPayload(Map<String, Object> m) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> reread = READER.readValue(READER.writeValueAsString(m), Map.class);
        return AuditChainSupport.canonicalPayload(event(reread));
    }

    private static Map<String, Object> column(Object v) {
        Map<String, Object> m = new HashMap<>();
        m.put("v", v);
        return m;
    }

    @Test
    void o1a_aSortedMapWithItsOwnComparatorIsJudgedByTheOrderItWrites() throws Exception {
        // why: the canonical mapper keeps a SortedMap's own order, the re-read map is key-sorted
        Map<String, Object> reverse = column(AuditSerialisationSamples.reverseSorted());
        assertThat(rereadPayload(reverse)).isNotEqualTo(AuditChainSupport.canonicalPayload(event(reverse)));

        refused(AuditSerialisationSamples.reverseSorted());
        refused(List.of(AuditSerialisationSamples.reverseSorted()));
        refused(Map.of("in", AuditSerialisationSamples.reverseSorted()));
        refused(AuditSerialisationSamples.caseInsensitive());
        assertThatThrownBy(() -> AuditChainSupport.requireRoundTripSafeValues("metadata",
                AuditSerialisationSamples.reverseSorted()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("metadata");

        // a sorted map whose order is the natural one still round-trips and is accepted
        accepted(new TreeMap<>(Map.of("b", 1, "a", 2)));
        accepted(AuditSerialisationSamples.caseInsensitiveButNaturalOrder());
        Map<String, Object> natural = column(AuditSerialisationSamples.caseInsensitiveButNaturalOrder());
        assertThat(rereadPayload(natural)).isEqualTo(AuditChainSupport.canonicalPayload(event(natural)));
    }

    @Test
    void o1ab_anEnumOrTypeWithACustomJsonFormIsJudgedByTheJsonItWrites() throws Exception {
        // why: the hash covers the custom form; jsonb and the reader see the same form
        assertThatThrownBy(() -> READER.readTree(READER.writeValueAsString(
                column(AuditSerialisationSamples.OversizedNumberCode.X))))
                .as("the reader really rejects the custom number").isNotNull();
        Map<String, Object> reverseMap = column(AuditSerialisationSamples.ReverseMapCode.X);
        assertThat(rereadPayload(reverseMap)).isNotEqualTo(AuditChainSupport.canonicalPayload(event(reverseMap)));

        refused(AuditSerialisationSamples.OversizedNumberCode.X);
        refused(AuditSerialisationSamples.LargeFloatingCode.X);
        refused(AuditSerialisationSamples.ReverseMapCode.X);
        refused(List.of(AuditSerialisationSamples.ReverseMapCode.X));
        refused(AuditSerialisationSamples.TooDeepCode.X);
        refused(AuditSerialisationSamples.CyclicCode.X);
        refused(new AuditSerialisationSamples.LargeFloatingList());
        refused(new AuditSerialisationSamples.UnsortedObjectList());
        // closed contract: a custom form is not verified, so it is refused even when it would happen to round-trip
        refused(AuditSerialisationSamples.MaxNumberCode.X);
        refused(AuditSerialisationSamples.SmallFloatingCode.X);
        refused(AuditSerialisationSamples.PlainMapCode.X);
        refused(new AuditSerialisationSamples.SortedObjectList());

        // the verified forms stay accepted: plain enums and wire-string enums such as the product's
        Map<String, Object> ok = new HashMap<>();
        ok.put("wire", AuditSerialisationSamples.WireStringCode.OK);
        ok.put("policy", com.example.endpointadmin.model.PolicyApprovalStatus.IN_REVIEW);
        ok.put("plain", Thread.State.RUNNABLE);
        assertThatCode(() -> AuditChainSupport.requireRoundTripSafeValues("metadata", ok)).doesNotThrowAnyException();
        assertThat(rereadPayload(ok)).isEqualTo(AuditChainSupport.canonicalPayload(event(ok)));
    }

    // ------------------------------------------------------------------ closed contract: what is hashed is what Hibernate stores

    /** The mapper Hibernate uses for the jsonb columns (its default: an ObjectMapper with the classpath modules). */
    private static final org.hibernate.type.format.jackson.JacksonJsonFormatMapper HIBERNATE =
            new org.hibernate.type.format.jackson.JacksonJsonFormatMapper();

    /** The canonical text of an event whose metadata went through Hibernate's own write and read. */
    private static String hibernatePayload(Map<String, Object> m) {
        String stored = HIBERNATE.toString(m, Map.class);
        Map<String, Object> reread = HIBERNATE.fromString(stored, Map.class);
        return AuditChainSupport.canonicalPayload(event(reread));
    }

    @Test
    void o1ab_formsHibernateWritesDifferentlyFromTheHashAreRefused() {
        // why: each of these hashes one JSON and is stored as another by Hibernate's mapper (real libraries)
        for (Object v : List.of(AuditSerialisationSamples.NullableCode.PRESENT, AuditSerialisationSamples.NullableCode.ABSENT,
                new AuditSerialisationSamples.TextNumberList(), AuditSerialisationSamples.TextNumberCode.X)) {
            Map<String, Object> m = column(v);
            assertThat(hibernatePayload(m)).as("mismatch for %s", describe(v))
                    .isNotEqualTo(AuditChainSupport.canonicalPayload(event(m)));
            refused(v);
        }
    }

    @Test
    void o1ab_aSelfReferringJsonValueIsRefusedWithoutSerialisingIt() {
        refused(AuditSerialisationSamples.SelfCode.X);
        refused(AuditSerialisationSamples.PingCode.X);
        refused(List.of(Map.of("k", AuditSerialisationSamples.PongCode.X)));
    }

    @Test
    void o1ab_closedContractBoundaries() {
        // accepted: JDK containers (whatever their implementation class), plain enums, wire-string enums
        accepted(new java.util.LinkedList<>(List.of(1, "a")));
        accepted(new java.util.ArrayDeque<>(List.of(2)));
        accepted(new java.util.HashSet<>(List.of("a")));
        accepted(java.util.Arrays.asList(1, 2));
        accepted(java.util.Collections.unmodifiableMap(new HashMap<>(Map.of("a", 1))));
        accepted(new java.util.concurrent.ConcurrentHashMap<>(Map.of("a", 1)));
        accepted(Map.of("k", List.of(1, 2)).values());
        accepted(AuditSerialisationSamples.PlainCode.ALPHA);
        accepted(AuditSerialisationSamples.WireFieldCode.OK);
        accepted(AuditSerialisationSamples.WireStringCode.OK);
        accepted(com.example.endpointadmin.model.PolicyChangeKind.values()[0]);
        accepted(com.example.endpointadmin.model.PolicyRiskTier.values()[0]);
        accepted(java.time.DayOfWeek.FRIDAY);

        // refused: collections outside the JDK (even unannotated), enums whose form is changed by an annotation,
        // a @JsonValue that is not a String, Jackson node classes outside the standard node package
        refused(new AuditSerialisationSamples.PlainList());
        refused(new HashMap<String, Object>() { });
        refused(AuditSerialisationSamples.FormattedCode.A);
        refused(AuditSerialisationSamples.RenamedCode.A);
        refused(AuditSerialisationSamples.SerializedCode.A);
        refused(AuditSerialisationSamples.ObjectValueCode.X);
        refused(new ObjectNode(NODES) { });
        refused(com.fasterxml.jackson.databind.node.MissingNode.getInstance());
        refused(AuditSerialisationSamples.OversizedNumberCode.X);   // @JsonValue BigInteger: not a String
    }

    @Test
    void o1ab_r5_customWritersThroughJsonSerializableOrASubclassAreRefused() {
        // why: each passes as a String-valued enum or an integer, but Hibernate's mapper writes
        // {"z":2,"a":1}; the hash keeps that order, the re-read map does not
        for (Object v : List.of(AuditSerialisationSamples.SerializableCode.X,
                AuditSerialisationSamples.InheritedSerializableCode.X,
                new AuditSerialisationSamples.CustomBigInteger(7))) {
            Map<String, Object> m = column(v);
            assertThat(HIBERNATE.toString(m, Map.class)).as("custom writer for %s", describe(v)).contains("{\"z\":2,\"a\":1}");
            assertThat(hibernatePayload(m)).as("mismatch for %s", describe(v))
                    .isNotEqualTo(AuditChainSupport.canonicalPayload(event(m)));
            refused(v);
            refused(List.of(Map.of("k", v)));
        }
        // a subclass is refused even without an annotation: only BigInteger itself is a verified integer
        refused(new AuditSerialisationSamples.PlainBigInteger(7));
        // unchanged: BigInteger itself and every constant of the product enums
        accepted(BigInteger.valueOf(7));
        accepted(digits(LIMITS.getMaxNumberLength()));
        for (Object c : List.of(com.example.endpointadmin.model.PolicyApprovalStatus.values(),
                com.example.endpointadmin.model.PolicyChangeKind.values(),
                com.example.endpointadmin.model.PolicyRiskTier.values())) {
            for (Object constant : (Object[]) c) {
                accepted(constant);
                Map<String, Object> m = column(constant);
                assertThat(hibernatePayload(m)).isEqualTo(AuditChainSupport.canonicalPayload(event(m)));
            }
        }
    }

    @Test
    void o1ab_everyAcceptedKindHashesIdenticallyAfterHibernatesOwnWriteAndRead() {
        ObjectNode node = NODES.objectNode();
        node.putArray("arr").add(1).add(0.25).add(BigInteger.TEN.pow(30));
        node.put("b", true).put("s", "x").putNull("z");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("s", "text");
        m.put("i", 42);
        m.put("l", -7L);
        m.put("sh", (short) 3);
        m.put("by", (byte) 1);
        m.put("big", BigInteger.TWO.pow(100).negate());
        m.put("d", 0.5);
        m.put("f", 0.25f);
        m.put("bool", true);
        m.put("nul", null);
        m.put("uuid", UUID.fromString("c0000000-0000-0000-0000-000000000001"));
        m.put("plain", AuditSerialisationSamples.PlainCode.BETA);
        m.put("wire", AuditSerialisationSamples.WireStringCode.OK);
        m.put("wireField", AuditSerialisationSamples.WireFieldCode.OK);
        m.put("policy", com.example.endpointadmin.model.PolicyApprovalStatus.APPROVED);
        m.put("tree", new TreeMap<>(Map.of("b", 1, "a", 2)));
        m.put("list", new ArrayList<>(List.of(1, "a", List.of(true))));
        m.put("set", Set.of("only"));
        m.put("ints", new int[]{1, -2});
        m.put("longs", new long[]{Long.MAX_VALUE});
        m.put("doubles", new double[]{0.5, 1.0E-5});
        m.put("objects", new Object[]{"a", 1});
        m.put("node", node);
        assertThatCode(() -> AuditChainSupport.requireRoundTripSafeValues("metadata", m)).doesNotThrowAnyException();
        assertThat(hibernatePayload(m)).isEqualTo(AuditChainSupport.canonicalPayload(event(m)));
    }

    // ------------------------------------------------------------------ reader limits (library-derived)

    private static BigInteger digits(int n) {
        return BigInteger.TEN.pow(n - 1);                   // 1 followed by n-1 zeros: exactly n digits
    }

    @Test
    void o1b_integerDigitLimitIsTheJacksonReaderLimit_bothSigns() throws Exception {
        int max = LIMITS.getMaxNumberLength();
        for (BigInteger v : List.of(digits(max), digits(max).negate())) {
            accepted(v);
            assertThatCode(() -> READER.readTree("{\"v\":" + v + "}")).doesNotThrowAnyException();
        }
        for (BigInteger v : List.of(digits(max + 1), digits(max + 1).negate())) {
            refused(v);
            refused(BigIntegerNode.valueOf(v));
            refused(List.of(v));
            assertThatThrownBy(() -> READER.readTree("{\"v\":" + v + "}"))
                    .as("the reader really rejects %d digits", max + 1).isNotNull();
        }
    }

    @Test
    void stringLengthLimitIsTheJacksonReaderLimit() {
        int max = LIMITS.getMaxStringLength();
        accepted("x".repeat(max));
        refused("x".repeat(max + 1));
        assertThatThrownBy(() -> READER.readTree("{\"v\":\"" + "x".repeat(max + 1) + "\"}")).isNotNull();
    }

    @Test
    void keyLengthLimitIsTheJacksonReaderLimit() {
        int max = LIMITS.getMaxNameLength();
        Map<String, Object> ok = Map.of("k".repeat(max), 1);
        Map<String, Object> tooLong = Map.of("k".repeat(max + 1), 1);
        assertThatCode(() -> AuditChainSupport.requireRoundTripSafeValues("metadata", ok)).doesNotThrowAnyException();
        assertThatThrownBy(() -> AuditChainSupport.requireRoundTripSafeValues("metadata", tooLong))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> READER.readTree("{\"" + "k".repeat(max + 1) + "\":1}")).isNotNull();
    }

    private static Map<String, Object> nested(int depth) {
        // depth = number of nested JSON objects in the column value, the column's root map being 1
        Map<String, Object> root = new HashMap<>();
        Map<String, Object> cur = root;
        for (int i = 1; i < depth; i++) {
            Map<String, Object> next = new HashMap<>();
            cur.put("n", next);
            cur = next;
        }
        cur.put("leaf", 1);
        return root;
    }

    @Test
    void nestingDepthLimitKeepsBothTheReaderAndTheCanonicalWriterWorking() throws Exception {
        // measured on Jackson 2.19.2: a column value nested to the reader/writer limit
        // still writes, re-reads and hashes identically; one level more fails on both
        int max = Math.min(LIMITS.getMaxNestingDepth(),
                com.fasterxml.jackson.core.StreamWriteConstraints.defaults().getMaxNestingDepth());
        Map<String, Object> deepest = nested(max);
        assertThatCode(() -> AuditChainSupport.requireRoundTripSafeValues("metadata", deepest)).doesNotThrowAnyException();
        String json = READER.writeValueAsString(deepest);
        @SuppressWarnings("unchecked")
        Map<String, Object> reread = READER.readValue(json, Map.class);
        assertThat(AuditChainSupport.canonicalPayload(event(reread)))
                .isEqualTo(AuditChainSupport.canonicalPayload(event(deepest)));

        Map<String, Object> tooDeep = nested(max + 1);
        assertThatThrownBy(() -> AuditChainSupport.requireRoundTripSafeValues("metadata", tooDeep))
                .isInstanceOf(IllegalArgumentException.class);
        // one level deeper fails on the reader or on the canonical writer
        boolean readerFails = false;
        boolean writerFails = false;
        try {
            READER.readValue(READER.writeValueAsString(tooDeep), Map.class);
        } catch (Exception e) {
            readerFails = true;
        }
        try {
            AuditChainSupport.canonicalPayload(event(tooDeep));
        } catch (Exception e) {
            writerFails = true;
        }
        assertThat(readerFails || writerFails).as("max + 1 is beyond a real library limit").isTrue();
    }

    record Pojo(String name, int count) {
    }

    @SuppressWarnings("unused")
    private static List<Object> unused() { return new ArrayList<>(); }

    @SuppressWarnings("unused")
    private static JsonNode unusedNode() { return null; }
}
