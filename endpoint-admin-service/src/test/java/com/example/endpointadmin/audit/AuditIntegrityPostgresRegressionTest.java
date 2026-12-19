package com.example.endpointadmin.audit;

import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.model.EndpointAuditEvent;
import com.example.endpointadmin.repository.EndpointAuditEventRepository;
import com.example.endpointadmin.service.EndpointAuditService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * BE-016 / AUDIT-001 — real-PostgreSQL regressions for the audit hash-chain. Every write commits in
 * its own transaction and every verification re-reads from Postgres, so the hash is recomputed from what
 * jsonb actually stored.
 *
 * <ul>
 *   <li><b>TRUNCATE</b>: {@code TRUNCATE} bypasses the V4 row-level append-only trigger; a statement-level
 *       trigger refuses it (as V65/V68/V80 do for their WORM tables). INSERT/SELECT keep working,
 *       UPDATE/DELETE stay refused, rollback and tenant chains are unaffected. A role without the
 *       TRUNCATE privilege is refused by PostgreSQL itself as well. The trigger is NOT a guarantee
 *       against a privileged role (the table owner or a superuser can disable triggers) — that is
 *       AUDIT-001, outside this test.</li>
 *   <li><b>jsonb round trip</b>: a floating-point value that jsonb does not give back in the same textual form
 *       (e.g. {@code 1.0E7} is stored as {@code 10000000}) made a correct row look tampered. Hash-chain
 *       v1 is unchanged; {@code record()} now refuses such values before anything is written, while
 *       every value that does round-trip keeps verifying. Existing rows are verified exactly as before.</li>
 * </ul>
 */
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({TimeConfig.class, EndpointAuditService.class, PgAdvisoryAuditChainLock.class, AuditIntegrityVerifier.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AuditIntegrityPostgresRegressionTest {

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
    }

    @Autowired private EndpointAuditService auditService;
    @Autowired private AuditIntegrityVerifier verifier;
    @Autowired private EndpointAuditEventRepository repository;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private DataSource dataSource;
    @Autowired private EntityManager entityManager;

    // ------------------------------------------------------------------ helpers

    private TransactionTemplate tx() {
        return new TransactionTemplate(txManager);
    }

    private EndpointAuditEvent commit(UUID tenant, String type, Map<String, Object> metadata,
                                      Map<String, Object> before, Map<String, Object> after) {
        return tx().execute(s -> auditService.record(tenant, null, null, type, "TEST_ACTION", "subject@test",
                "corr-" + type, metadata, before, after));
    }

    private EndpointAuditEvent commit(UUID tenant, String type) {
        return commit(tenant, type, Map.of("e", type), null, null);
    }

    private long count(String where, Object... args) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM endpoint_audit_events WHERE " + where)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private void sql(String statement) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(statement);
        }
    }

    private static Map<String, Object> one(String key, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put(key, value);
        return m;
    }

    // ------------------------------------------------------------------ TRUNCATE

    @Test
    void z1_truncateIsRefused_andEveryRowAndChainSurvives() throws Exception {
        UUID t1 = UUID.fromString("a1000000-0000-0000-0000-000000000001");
        UUID t2 = UUID.fromString("a1000000-0000-0000-0000-000000000002");
        commit(t1, "Z1_A");
        commit(t2, "Z1_B");
        commit(t1, "Z1_C");
        long before = count("true");

        assertThatThrownBy(() -> sql("TRUNCATE endpoint_audit_events"))
                .isInstanceOf(SQLException.class).hasMessageContaining("append-only");
        assertThatThrownBy(() -> sql("TRUNCATE endpoint_audit_events CASCADE"))
                .isInstanceOf(SQLException.class).hasMessageContaining("append-only");

        assertThat(count("true")).isEqualTo(before);
        assertThat(verifier.verifyTenant(t1).valid()).isTrue();
        assertThat(verifier.verifyTenant(t1).checkedCount()).isEqualTo(2);
        assertThat(verifier.verifyTenant(t2).valid()).isTrue();
        assertThat(verifier.verifyTenant(t2).checkedCount()).isEqualTo(1);
    }

    @Test
    void z1_insertAndSelectStillWork_updateAndDeleteStayRefused() throws Exception {
        UUID t = UUID.fromString("a1000000-0000-0000-0000-000000000003");
        EndpointAuditEvent e = commit(t, "Z1_RW");
        assertThat(count("id = ?", e.getId())).isEqualTo(1);
        assertThatThrownBy(() -> sql("UPDATE endpoint_audit_events SET action = 'X' WHERE id = '" + e.getId() + "'"))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> sql("DELETE FROM endpoint_audit_events WHERE id = '" + e.getId() + "'"))
                .hasMessageContaining("append-only");
        assertThat(count("id = ? AND action = 'TEST_ACTION'", e.getId())).isEqualTo(1);
    }

    @Test
    void z1_aRefusedTruncateRollsBackItsTransaction_andTheChainContinues() throws Exception {
        UUID t = UUID.fromString("a1000000-0000-0000-0000-000000000004");
        EndpointAuditEvent first = commit(t, "Z1_TX_1");
        assertThatThrownBy(() -> tx().executeWithoutResult(s -> {
            auditService.record(t, null, null, "Z1_TX_ROLLED_BACK", "TEST_ACTION", "subject@test", "c",
                    Map.of(), null, null);
            entityManager.flush();
            entityManager.createNativeQuery("TRUNCATE endpoint_audit_events").executeUpdate();
        })).hasStackTraceContaining("append-only");
        assertThat(count("tenant_id = ? AND event_type = 'Z1_TX_ROLLED_BACK'", t)).isZero();

        EndpointAuditEvent next = commit(t, "Z1_TX_2");
        assertThat(next.getPrevEventHash()).isEqualTo(first.getEventHash());
        assertThat(verifier.verifyTenant(t).valid()).isTrue();
        assertThat(verifier.verifyTenant(t).checkedCount()).isEqualTo(2);
    }

    @Test
    void z1_aRoleWithoutTheTruncatePrivilegeIsAlsoRefusedByPostgres() throws Exception {
        commit(UUID.fromString("a1000000-0000-0000-0000-000000000005"), "Z1_ROLE");
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'be016_audit_app') "
                    + "THEN CREATE ROLE be016_audit_app NOLOGIN; END IF; END $$");
            st.execute("GRANT USAGE ON SCHEMA public TO be016_audit_app");
            st.execute("GRANT SELECT, INSERT ON endpoint_audit_events TO be016_audit_app");
            st.execute("SET ROLE be016_audit_app");
            try {
                try (ResultSet rs = st.executeQuery("SELECT count(*) FROM endpoint_audit_events")) {
                    assertThat(rs.next()).isTrue();
                }
                assertThatThrownBy(() -> st.execute("TRUNCATE endpoint_audit_events"))
                        .hasMessageContaining("permission denied");
            } finally {
                st.execute("RESET ROLE");
            }
        }
        assertThat(count("true")).isPositive();
    }

    // ------------------------------------------------------------------ jsonb round trip

    @Test
    void o1_aLargeScientificDoubleIsRefusedBeforeAnythingIsWritten_andTheChainStaysValid() throws Exception {
        UUID t = UUID.fromString("b1000000-0000-0000-0000-000000000001");
        EndpointAuditEvent first = commit(t, "O1_FIRST");
        assertThatThrownBy(() -> commit(t, "O1_BIG_DOUBLE", one("d", 1.0E7), null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("metadata.d");
        assertThat(count("tenant_id = ? AND event_type = 'O1_BIG_DOUBLE'", t)).isZero();

        EndpointAuditEvent next = commit(t, "O1_NEXT");
        assertThat(next.getPrevEventHash()).isEqualTo(first.getEventHash());
        AuditIntegrityVerifier.Result r = verifier.verifyTenant(t);
        assertThat(r.valid()).as(r.message()).isTrue();
        assertThat(r.checkedCount()).isEqualTo(2);
    }

    @Test
    void o1_valuesThatJsonbDoesNotRoundTripAreRefusedWhereverTheyAppear() {
        UUID t = UUID.fromString("b1000000-0000-0000-0000-000000000002");
        List<Object> unsupported = List.of(1.0E7, 1.5E7, 1.23456789E7, -5.0E9, 1.0E300, -0.0,
                Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1.0E7f,
                new BigDecimal("1.50"), new BigDecimal("0.123456789012345678901234567890"), new BigDecimal("10000000"));
        for (Object v : unsupported) {
            assertThatThrownBy(() -> commit(t, "O1_META", one("v", v), null, null))
                    .as("metadata %s (%s)", v, v.getClass().getSimpleName())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> commit(t, "O1_NESTED", Map.of("outer", Map.of("inner", List.of(1, v))), null, null))
                    .as("nested %s", v).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("metadata.outer.inner[1]");
            assertThatThrownBy(() -> commit(t, "O1_BEFORE", Map.of(), one("v", v), null))
                    .as("before_state %s", v).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("before_state.v");
            assertThatThrownBy(() -> commit(t, "O1_AFTER", Map.of(), null, one("v", v)))
                    .as("after_state %s", v).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("after_state.v");
        }
        assertThat(verifier.verifyTenant(t).checkedCount()).isZero();
    }

    @Test
    void o1_integersDecimalsNegativesAndHighPrecisionThatRoundTripStillVerify() {
        UUID t = UUID.fromString("b1000000-0000-0000-0000-000000000003");
        Map<String, Object> ints = new LinkedHashMap<>();
        ints.put("zero", 0);
        ints.put("neg", -1);
        ints.put("intMin", Integer.MIN_VALUE);
        ints.put("intMax", Integer.MAX_VALUE);
        ints.put("longMin", Long.MIN_VALUE);
        ints.put("longMax", Long.MAX_VALUE);
        ints.put("tenMillion", 10_000_000);
        ints.put("bigPos", BigInteger.TWO.pow(100));
        ints.put("bigNeg", BigInteger.TWO.pow(100).negate());
        Map<String, Object> decimals = new LinkedHashMap<>();
        decimals.put("half", 0.5);
        decimals.put("negQuarter", -3.25);
        decimals.put("hundred", 100.0);
        decimals.put("justBelow1e7", 9_999_999.0);
        decimals.put("justBelow1e7Frac", 9_999_999.5);
        decimals.put("negJustBelow", -9_999_999.99);
        decimals.put("highPrecision", 0.1 + 0.2);
        decimals.put("tiny", 1.0E-5);
        decimals.put("tinyNeg", -2.5E-4);
        decimals.put("tinier", 1.234E-10);
        decimals.put("float", 0.1f);
        commit(t, "O1_INTS", ints, null, null);
        commit(t, "O1_DECIMALS", decimals, Map.of("n", List.of(1, -2, 0.75)), Map.of("m", Map.of("x", -0.001)));
        AuditIntegrityVerifier.Result r = verifier.verifyTenant(t);
        assertThat(r.valid()).as(r.message()).isTrue();
        assertThat(r.checkedCount()).isEqualTo(2);
    }

    @Test
    void o1_distinctValuesKeepDistinctHashesAfterTheJsonbRoundTrip() {
        UUID t = UUID.fromString("b1000000-0000-0000-0000-000000000004");
        Object[][] pairs = {
                {10_000_000, 10_000_001}, {0.1, 0.1 + 0.2 - 0.2}, {-1, 1}, {1, "1"}, {1, 1.0}, {0.5, -0.5},
                {BigInteger.TWO.pow(100), BigInteger.TWO.pow(100).add(BigInteger.ONE)}};
        for (Object[] p : pairs) {
            EndpointAuditEvent a = commit(t, "O1_PAIR", one("v", p[0]), null, null);
            EndpointAuditEvent b = commit(t, "O1_PAIR", one("v", p[1]), null, null);
            Map<String, Object> storedA = repository.findById(a.getId()).orElseThrow().getMetadata();
            Map<String, Object> storedB = repository.findById(b.getId()).orElseThrow().getMetadata();
            // identical fixed fields; only the stored (re-read) metadata differs
            assertThat(AuditChainSupport.computeEventHash(null, fixedEvent(storedA)))
                    .as("%s vs %s", p[0], p[1])
                    .isNotEqualTo(AuditChainSupport.computeEventHash(null, fixedEvent(storedB)));
        }
        assertThat(verifier.verifyTenant(t).valid()).isTrue();
    }

    private static EndpointAuditEvent fixedEvent(Map<String, Object> metadata) {
        EndpointAuditEvent e = new EndpointAuditEvent();
        e.setId(UUID.fromString("00000000-0000-0000-0000-0000000000aa"));
        e.setTenantId(UUID.fromString("00000000-0000-0000-0000-0000000000bb"));
        e.setEventType("FIXED");
        e.setAction("FIXED");
        e.setMetadata(metadata);
        e.setEventHashAlg(AuditChainSupport.HASH_ALGORITHM);
        e.setEventHashVersion(AuditChainSupport.HASH_VERSION);
        e.setOccurredAt(Instant.parse("2026-12-16T00:00:00Z"));
        return e;
    }

    @Test
    void o1_existingV1RowsAreVerifiedExactlyAsBefore_noHistoryIsRewritten() throws Exception {
        // A row written before this change (hash computed by the unchanged v1 algorithm and inserted directly):
        // a supported value keeps verifying; a pre-change 1.0E7 row is still reported, not silently rewritten.
        UUID ok = UUID.fromString("b1000000-0000-0000-0000-000000000005");
        UUID legacy = UUID.fromString("b1000000-0000-0000-0000-000000000006");
        String okHash = insertPreChangeRow(ok, Map.of("d", 0.5, "i", 42));
        String legacyHash = insertPreChangeRow(legacy, Map.of("d", 1.0E7));

        AuditIntegrityVerifier.Result okResult = verifier.verifyTenant(ok);
        assertThat(okResult.valid()).as(okResult.message()).isTrue();
        assertThat(verifier.verifyTenant(legacy).valid()).isFalse();
        assertThat(count("tenant_id = ? AND event_hash = ?", ok, okHash)).isEqualTo(1);
        assertThat(count("tenant_id = ? AND event_hash = ?", legacy, legacyHash)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ supported-type contract on PostgreSQL

    private static BigInteger digits(int n) {
        return BigInteger.TEN.pow(n - 1);                    // exactly n digits
    }

    @Test
    void o1ab_everySupportedContainerAndNodeKindRoundTripsThroughJsonb() {
        UUID t = UUID.fromString("b1000000-0000-0000-0000-000000000007");
        com.fasterxml.jackson.databind.node.JsonNodeFactory nodes = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        com.fasterxml.jackson.databind.node.ObjectNode node = nodes.objectNode();   // fields in sorted order
        node.putArray("arr").add(1).add(nodes.objectNode().put("deep", 0.25)).add(BigInteger.TEN.pow(40));
        node.put("b", true).put("d", 0.5).put("i", -3).put("s", "x").putNull("z");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ints", new int[]{1, -2});
        m.put("longs", new long[]{Long.MIN_VALUE, Long.MAX_VALUE});
        m.put("shorts", new short[]{3});
        m.put("bools", new boolean[]{true, false});
        m.put("doubles", new double[]{0.5, -3.25, 9_999_999.0, 1.0E-5});
        m.put("floats", new float[]{0.25f, 0.1f});
        m.put("objects", new Object[]{"a", 1, List.of(2, 0.75)});
        m.put("set", java.util.Set.of("only"));
        m.put("uuid", UUID.fromString("c0000000-0000-0000-0000-000000000001"));
        m.put("enum", Thread.State.RUNNABLE);
        m.put("tree", new java.util.TreeMap<>(Map.of("b", 1, "a", 2)));
        m.put("node", node);
        Map<String, Object> deep = new HashMap<>();
        Map<String, Object> cur = deep;
        for (int i = 0; i < 40; i++) {                       // nested maps and lists alternate
            Map<String, Object> next = new HashMap<>();
            cur.put("l", List.of(i, next));
            cur = next;
        }
        cur.put("leaf", -0.125);
        commit(t, "O1AB_KINDS", m, Map.of("deep", deep), Map.of("node", node));
        // jsonb re-orders object keys and the re-read map is key-sorted: an unsorted node would not verify
        com.fasterxml.jackson.databind.node.ObjectNode unsorted = nodes.objectNode().put("s", "x").put("i", 1);
        assertThatThrownBy(() -> commit(t, "O1AB_UNSORTED_NODE", one("node", unsorted), null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("metadata.node");
        AuditIntegrityVerifier.Result r = verifier.verifyTenant(t);
        assertThat(r.valid()).as(r.message()).isTrue();
        assertThat(r.checkedCount()).isEqualTo(1);
    }

    @Test
    void o1b_theReaderDigitLimitHoldsOnPostgres_bothSigns() throws Exception {
        UUID t = UUID.fromString("b1000000-0000-0000-0000-000000000008");
        int max = com.fasterxml.jackson.core.StreamReadConstraints.defaults().getMaxNumberLength();
        commit(t, "O1B_MAX_POS", one("v", digits(max)), null, null);
        commit(t, "O1B_MAX_NEG", one("v", digits(max).negate()), null, null);
        for (BigInteger v : List.of(digits(max + 1), digits(max + 1).negate())) {
            assertThatThrownBy(() -> commit(t, "O1B_OVER", one("v", v), null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("metadata.v");
        }
        assertThat(count("tenant_id = ? AND event_type = 'O1B_OVER'", t)).isZero();
        AuditIntegrityVerifier.Result r = verifier.verifyTenant(t);
        assertThat(r.valid()).as(r.message()).isTrue();
        assertThat(r.checkedCount()).isEqualTo(2);
    }

    @Test
    void o1ab_aRefusedAuditRollsBackTheFlushedBusinessWrite_inEveryColumn_andTheChainContinues() throws Exception {
        UUID t = UUID.fromString("b1000000-0000-0000-0000-000000000009");
        sql("CREATE TABLE IF NOT EXISTS o1_business_probe (id uuid PRIMARY KEY)");
        EndpointAuditEvent first = commit(t, "O1AB_FIRST");
        Map<String, Object> bad = one("v", Map.of(1, "non-string key"));
        for (int column = 0; column < 3; column++) {
            UUID businessRow = UUID.randomUUID();
            final int c = column;
            assertThatThrownBy(() -> tx().executeWithoutResult(s -> {
                entityManager.createNativeQuery("INSERT INTO o1_business_probe (id) VALUES (?1)")
                        .setParameter(1, businessRow).executeUpdate();
                entityManager.flush();
                auditService.record(t, null, null, "O1AB_REFUSED", "TEST_ACTION", "subject@test", "c",
                        c == 0 ? bad : Map.of(), c == 1 ? bad : null, c == 2 ? bad : null);
            })).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(List.of("metadata.v", "before_state.v", "after_state.v").get(c));
            assertThat(countIn("o1_business_probe", businessRow)).as("business write of column %d", c).isZero();
        }
        assertThat(count("tenant_id = ? AND event_type = 'O1AB_REFUSED'", t)).isZero();

        EndpointAuditEvent next = commit(t, "O1AB_NEXT");
        assertThat(next.getPrevEventHash()).isEqualTo(first.getEventHash());
        AuditIntegrityVerifier.Result r = verifier.verifyTenant(t);
        assertThat(r.valid()).as(r.message()).isTrue();
        assertThat(r.checkedCount()).isEqualTo(2);
    }

    @Test
    void o1ab_valuesAreJudgedByTheJsonTheyWrite_onPostgres() throws Exception {
        // a sorted map with its own comparator and custom JSON forms (@JsonValue, @JsonSerialize): the ones that
        // round-trip verify from what jsonb stored, the others are refused before anything is written
        UUID t = UUID.fromString("b1000000-0000-0000-0000-000000000010");
        sql("CREATE TABLE IF NOT EXISTS o1_business_probe (id uuid PRIMARY KEY)");
        EndpointAuditEvent first = commit(t, "O1AB_SER_FIRST");

        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("wire", AuditSerialisationSamples.WireStringCode.OK);
        ok.put("wireField", AuditSerialisationSamples.WireFieldCode.OK);
        ok.put("policy", com.example.endpointadmin.model.PolicyApprovalStatus.IN_REVIEW);
        ok.put("plain", AuditSerialisationSamples.PlainCode.ALPHA);
        ok.put("natural", AuditSerialisationSamples.caseInsensitiveButNaturalOrder());
        EndpointAuditEvent accepted = commit(t, "O1AB_SER_OK", ok, Map.of("tree", new java.util.TreeMap<>(Map.of("b", 1, "a", 2))),
                Map.of("e", com.example.endpointadmin.model.PolicyRiskTier.values()[0]));

        List<Object> refused = List.of(
                AuditSerialisationSamples.NullableCode.PRESENT,
                AuditSerialisationSamples.NullableCode.ABSENT,
                new AuditSerialisationSamples.TextNumberList(),
                AuditSerialisationSamples.TextNumberCode.X,
                AuditSerialisationSamples.SelfCode.X,
                AuditSerialisationSamples.PingCode.X,
                AuditSerialisationSamples.MaxNumberCode.X,
                AuditSerialisationSamples.SmallFloatingCode.X,
                AuditSerialisationSamples.PlainMapCode.X,
                new AuditSerialisationSamples.SortedObjectList(),
                AuditSerialisationSamples.reverseSorted(),
                List.of(AuditSerialisationSamples.reverseSorted()),
                AuditSerialisationSamples.caseInsensitive(),
                AuditSerialisationSamples.OversizedNumberCode.X,
                AuditSerialisationSamples.LargeFloatingCode.X,
                AuditSerialisationSamples.ReverseMapCode.X,
                AuditSerialisationSamples.TooDeepCode.X,
                new AuditSerialisationSamples.LargeFloatingList(),
                new AuditSerialisationSamples.UnsortedObjectList(),
                AuditSerialisationSamples.SerializableCode.X,
                AuditSerialisationSamples.InheritedSerializableCode.X,
                new AuditSerialisationSamples.CustomBigInteger(7),
                new AuditSerialisationSamples.PlainBigInteger(7));
        for (Object v : refused) {
            assertThatThrownBy(() -> commit(t, "O1AB_SER_REFUSED", one("v", v), null, null))
                    .as("refused: %s", v.getClass().getSimpleName())
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("metadata.v");
        }
        // a refusal in after_state rolls back the business write flushed earlier in the same transaction
        UUID businessRow = UUID.randomUUID();
        assertThatThrownBy(() -> tx().executeWithoutResult(s -> {
            entityManager.createNativeQuery("INSERT INTO o1_business_probe (id) VALUES (?1)")
                    .setParameter(1, businessRow).executeUpdate();
            entityManager.flush();
            auditService.record(t, null, null, "O1AB_SER_REFUSED", "TEST_ACTION", "subject@test", "c",
                    Map.of(), null, one("v", AuditSerialisationSamples.OversizedNumberCode.X));
        })).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("after_state.v");
        assertThat(countIn("o1_business_probe", businessRow)).isZero();
        assertThat(count("tenant_id = ? AND event_type = 'O1AB_SER_REFUSED'", t)).isZero();

        EndpointAuditEvent next = commit(t, "O1AB_SER_NEXT");
        assertThat(next.getPrevEventHash()).isEqualTo(accepted.getEventHash());
        assertThat(accepted.getPrevEventHash()).isEqualTo(first.getEventHash());
        AuditIntegrityVerifier.Result r = verifier.verifyTenant(t);
        assertThat(r.valid()).as(r.message()).isTrue();
        assertThat(r.checkedCount()).isEqualTo(3);
    }

    private long countIn(String table, UUID id) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM " + table + " WHERE id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private String insertPreChangeRow(UUID tenant, Map<String, Object> metadata) throws Exception {
        EndpointAuditEvent e = new EndpointAuditEvent();
        e.setId(UUID.randomUUID());
        e.setTenantId(tenant);
        e.setEventType("PRE_CHANGE");
        e.setAction("TEST_ACTION");
        e.setPerformedBySubject("subject@test");
        e.setCorrelationId("corr");
        e.setMetadata(metadata);
        e.setEventHashAlg(AuditChainSupport.HASH_ALGORITHM);
        e.setEventHashVersion(AuditChainSupport.HASH_VERSION);
        e.setOccurredAt(AuditChainSupport.normalizeTimestamp(Instant.now().truncatedTo(ChronoUnit.MICROS)));
        String hash = AuditChainSupport.computeEventHash(null, e);
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(metadata);
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("INSERT INTO endpoint_audit_events (id, tenant_id, event_type, "
                     + "action, performed_by_subject, correlation_id, metadata, occurred_at, prev_event_hash, event_hash, "
                     + "event_hash_alg, event_hash_version) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, NULL, ?, ?, ?)")) {
            ps.setObject(1, e.getId());
            ps.setObject(2, tenant);
            ps.setString(3, e.getEventType());
            ps.setString(4, e.getAction());
            ps.setString(5, e.getPerformedBySubject());
            ps.setString(6, e.getCorrelationId());
            ps.setString(7, json);
            ps.setObject(8, java.time.OffsetDateTime.ofInstant(e.getOccurredAt(), java.time.ZoneOffset.UTC));
            ps.setString(9, hash);
            ps.setString(10, e.getEventHashAlg());
            ps.setInt(11, e.getEventHashVersion());
            ps.executeUpdate();
        }
        return hash;
    }
}
