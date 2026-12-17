package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.PgAdvisoryAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.dto.v1.admin.AdminDisplayPolicyAssetResponse;
import com.example.endpointadmin.security.AdminTenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #1203 — every stored wallpaper image leaves an audit trail, written in the same
 * transaction as the image (real PG 16 + Flyway + the genuine audit chain lock):
 * who uploaded it, for which tenant, when, and which image (asset id + hash, type,
 * size) — never the image bytes. A refused or failed upload leaves neither an image
 * nor an audit row.
 */
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
        TimeConfig.class,
        DisplayPolicyAssetService.class,
        EndpointAuditService.class,
        PgAdvisoryAuditChainLock.class
})
class DisplayPolicyAssetAuditPostgresIntegrationTest {

    private static final String EVENT = "ENDPOINT_DISPLAY_POLICY_ASSET_UPLOADED";
    private static final String ACTION = "UPLOAD_ENDPOINT_DISPLAY_POLICY_ASSET";

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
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
        registry.add("endpoint-admin.display-policy.enabled", () -> "true");
    }

    @Autowired private DisplayPolicyAssetService assetService;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void aStoredUploadWritesOneAuditRow_withActorTenantAssetAndHash_butNoImageBytes() {
        UUID tenant = UUID.randomUUID();
        byte[] png = png(4096);
        String sha = DisplayPolicyAssetService.sha256Hex(png);

        AdminDisplayPolicyAssetResponse res = assetService.upload(ctx(tenant, "alice@example.com"), png, "image/png");

        assertThat(res.created()).isTrue();
        List<Map<String, Object>> rows = auditRows(tenant);
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(row.get("action")).isEqualTo(ACTION);
        assertThat(row.get("performed_by_subject")).isEqualTo("alice@example.com");
        assertThat(row.get("device_id")).isNull();
        assertThat(row.get("command_id")).isNull();
        assertThat(row.get("occurred_at")).isNotNull();
        assertThat(row.get("event_hash")).as("on the tenant's audit hash chain").isNotNull();
        String assetId = jdbc.queryForObject("SELECT id::text FROM endpoint_display_policy_assets "
                + "WHERE tenant_id = ? AND sha256 = ?", String.class, tenant, sha);
        assertThat(row.get("correlation_id")).isEqualTo(assetId);
        assertThat(row.get("m_asset_id")).isEqualTo(assetId);
        assertThat(row.get("m_sha256")).isEqualTo(sha);
        assertThat(row.get("m_content_type")).isEqualTo("image/png");
        assertThat(row.get("m_size_bytes")).isEqualTo(String.valueOf(png.length));
        String everything = String.valueOf(row.get("metadata_text")) + row.get("after_text") + row.get("before_text");
        assertThat(everything.length()).as("audit carries a reference, not the image").isLessThan(1_000);
        assertThat(everything).doesNotContain("iVBORw0KGgo");   // base64 of the PNG magic
    }

    @Test
    void reuploadingTheSameBytesWritesNoSecondAuditRow() {
        UUID tenant = UUID.randomUUID();
        byte[] png = png(2048);
        assetService.upload(ctx(tenant, "alice@example.com"), png, "image/png");
        AdminDisplayPolicyAssetResponse again = assetService.upload(ctx(tenant, "bob@example.com"), png, "image/png");

        assertThat(again.created()).isFalse();
        assertThat(auditRows(tenant)).hasSize(1);
    }

    @Test
    void refusedUploadsStoreNothingAndAuditNothing() {
        UUID tenant = UUID.randomUUID();
        byte[] exe = new byte[256];
        exe[0] = 'M';
        exe[1] = 'Z';
        List<Runnable> refused = List.of(
                () -> assetService.upload(ctx(tenant, "mallory@example.com"), new byte[0], "image/png"),
                () -> assetService.upload(ctx(tenant, "mallory@example.com"),
                        png(DisplayPolicyAssetService.MAX_ASSET_BYTES + 1), "image/png"),
                () -> assetService.upload(ctx(tenant, "mallory@example.com"), exe, "image/png"),
                () -> assetService.upload(ctx(tenant, "mallory@example.com"), png(512), "image/jpeg"));
        for (Runnable upload : refused) {
            assertThatThrownBy(upload::run).isInstanceOf(ResponseStatusException.class);
        }
        assertThat(assetCount(tenant)).isZero();
        assertThat(auditRows(tenant)).isEmpty();
    }

    @Test
    void ifTheAuditWriteFailsTheImageIsNotStoredEither() {
        UUID tenant = UUID.randomUUID();
        // Test-only fault: make the audit insert for THIS tenant fail inside the database.
        jdbc.execute("CREATE OR REPLACE FUNCTION ev_fail_audit() RETURNS trigger AS $$ BEGIN "
                + "IF NEW.tenant_id = '" + tenant + "'::uuid THEN RAISE EXCEPTION 'test audit failure'; END IF; "
                + "RETURN NEW; END $$ LANGUAGE plpgsql");
        jdbc.execute("CREATE TRIGGER ev_fail_audit BEFORE INSERT ON endpoint_audit_events "
                + "FOR EACH ROW EXECUTE FUNCTION ev_fail_audit()");
        try {
            assertThatThrownBy(() -> assetService.upload(ctx(tenant, "alice@example.com"), png(1024), "image/png"))
                    .isInstanceOf(RuntimeException.class);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS ev_fail_audit ON endpoint_audit_events");
            jdbc.execute("DROP FUNCTION IF EXISTS ev_fail_audit()");
        }
        assertThat(assetCount(tenant)).as("image rolled back with the failed audit").isZero();
        assertThat(auditRows(tenant)).isEmpty();
    }

    @Test
    void eachTenantAuditsItsOwnUpload_andNoTenantSeesAnothersRow() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        byte[] png = png(3000);
        assetService.upload(ctx(a, "alice@a.example"), png, "image/png");
        assetService.upload(ctx(b, "bob@b.example"), png, "image/png");

        assertThat(auditRows(a)).singleElement().satisfies(r ->
                assertThat(r.get("performed_by_subject")).isEqualTo("alice@a.example"));
        assertThat(auditRows(b)).singleElement().satisfies(r ->
                assertThat(r.get("performed_by_subject")).isEqualTo("bob@b.example"));
        assertThat(auditRows(a).get(0).get("m_asset_id")).isNotEqualTo(auditRows(b).get(0).get("m_asset_id"));
    }

    @Test
    void concurrentIdenticalUploadsStoreOneImageAndOneAuditRow() throws Exception {
        UUID tenant = UUID.randomUUID();
        byte[] png = png(8192);
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<CompletableFuture<AdminDisplayPolicyAssetResponse>> calls = new java.util.ArrayList<>();
            for (int i = 0; i < 6; i++) {
                String subject = "admin" + i + "@example.com";
                calls.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return assetService.upload(ctx(tenant, subject), png, "image/png");
                }, pool));
            }
            go.countDown();
            long created = 0;
            for (CompletableFuture<AdminDisplayPolicyAssetResponse> c : calls) {
                if (c.get(60, TimeUnit.SECONDS).created()) {
                    created++;
                }
            }
            assertThat(created).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(assetCount(tenant)).isEqualTo(1);
        assertThat(auditRows(tenant)).hasSize(1);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private List<Map<String, Object>> auditRows(UUID tenant) {
        return jdbc.queryForList("SELECT action, performed_by_subject, correlation_id, device_id, command_id, "
                + "occurred_at, event_hash, metadata::text AS metadata_text, after_state::text AS after_text, "
                + "before_state::text AS before_text, metadata->>'assetId' AS m_asset_id, "
                + "metadata->>'sha256' AS m_sha256, metadata->>'contentType' AS m_content_type, "
                + "metadata->>'sizeBytes' AS m_size_bytes "
                + "FROM endpoint_audit_events WHERE tenant_id = ? AND event_type = ? ORDER BY occurred_at",
                tenant, EVENT);
    }

    private int assetCount(UUID tenant) {
        return jdbc.queryForObject("SELECT count(*) FROM endpoint_display_policy_assets WHERE tenant_id = ?",
                Integer.class, tenant);
    }

    private static AdminTenantContext ctx(UUID tenant, String subject) {
        return new AdminTenantContext(tenant, subject);
    }

    private static byte[] png(int size) {
        byte[] b = new byte[size];
        byte[] magic = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
        System.arraycopy(magic, 0, b, 0, magic.length);
        for (int i = magic.length; i < size; i++) {
            b[i] = (byte) (i % 256);
        }
        return b;
    }
}
