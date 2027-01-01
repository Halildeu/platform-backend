package com.example.siteops.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Requests waiting to be handed to somebody, and what became of them. */
@Repository
public class RequestStore {

    private static final String COLUMNS = """
            id, org_id, ref_no, requester_person_id, requester_chat_id, requester_label, body, status, task_id
            """;

    private final JdbcClient jdbc;
    private final Clock clock;

    public RequestStore(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Records a new request. Call inside a transaction. */
    public SupportRequest open(UUID orgId, UUID requesterPersonId, String chatId, String label, String body) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        SupportRequest request = new SupportRequest(UUID.randomUUID(), orgId, nextRefNo(orgId), requesterPersonId,
                chatId, label, body, SupportRequest.Status.OPEN, null);
        jdbc.sql("""
                INSERT INTO support_request (id, org_id, ref_no, requester_person_id, requester_chat_id,
                                             requester_label, body, status, created_at, updated_at)
                VALUES (:id, :orgId, :refNo, :personId, :chatId, :label, :body, 'OPEN', :now, :now)
                """)
                .param("id", request.id())
                .param("orgId", orgId)
                .param("refNo", request.refNo())
                .param("personId", requesterPersonId)
                .param("chatId", chatId)
                .param("label", label)
                .param("body", body)
                .param("now", now)
                .update();
        return request;
    }

    /** Same queueing as task numbers: the counter row's lock hands them out one by one. */
    private long nextRefNo(UUID orgId) {
        jdbc.sql("INSERT INTO support_request_ref_counter (org_id, last_no) VALUES (:orgId, 0) ON CONFLICT DO NOTHING")
                .param("orgId", orgId)
                .update();
        int advanced = jdbc.sql("UPDATE support_request_ref_counter SET last_no = last_no + 1 WHERE org_id = :orgId")
                .param("orgId", orgId)
                .update();
        if (advanced != 1) {
            throw new IllegalStateException("request number counter missing for organisation");
        }
        return jdbc.sql("SELECT last_no FROM support_request_ref_counter WHERE org_id = :orgId")
                .param("orgId", orgId)
                .query(Long.class)
                .single();
    }

    /** Requests nobody has decided on yet, oldest first. */
    public List<SupportRequest> findOpen(UUID orgId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM support_request WHERE org_id = :orgId AND status = 'OPEN'"
                        + " ORDER BY ref_no")
                .param("orgId", orgId)
                .query(RequestStore::map)
                .list();
    }

    public long countOpen(UUID orgId) {
        return jdbc.sql("SELECT COUNT(*) FROM support_request WHERE org_id = :orgId AND status = 'OPEN'")
                .param("orgId", orgId)
                .query(Long.class)
                .single();
    }

    public Optional<SupportRequest> findByRefNo(UUID orgId, long refNo) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM support_request WHERE org_id = :orgId AND ref_no = :refNo")
                .param("orgId", orgId)
                .param("refNo", refNo)
                .query(RequestStore::map)
                .optional();
    }

    /** The request a task came from, if it came from one. */
    public Optional<SupportRequest> findByTask(UUID orgId, UUID taskId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM support_request WHERE org_id = :orgId AND task_id = :taskId")
                .param("orgId", orgId)
                .param("taskId", taskId)
                .query(RequestStore::map)
                .optional();
    }

    /**
     * Hands an open request on as the given task.
     *
     * @return false when somebody else decided on it first; the caller then
     *         undoes the task it made
     */
    public boolean markAssigned(UUID orgId, UUID id, UUID taskId, UUID decidedBy) {
        return jdbc.sql("""
                UPDATE support_request
                   SET status = 'ASSIGNED', task_id = :taskId, decided_by = :by, updated_at = :now
                 WHERE org_id = :orgId AND id = :id AND status = 'OPEN'
                """)
                .param("taskId", taskId)
                .param("by", decidedBy)
                .param("now", OffsetDateTime.now(clock))
                .param("orgId", orgId)
                .param("id", id)
                .update() == 1;
    }

    /** Closes an open request without making a task of it. */
    public boolean markDismissed(UUID orgId, UUID id, UUID decidedBy) {
        return jdbc.sql("""
                UPDATE support_request SET status = 'DISMISSED', decided_by = :by, updated_at = :now
                 WHERE org_id = :orgId AND id = :id AND status = 'OPEN'
                """)
                .param("by", decidedBy)
                .param("now", OffsetDateTime.now(clock))
                .param("orgId", orgId)
                .param("id", id)
                .update() == 1;
    }

    public long countOpenFrom(UUID orgId, String chatId) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM support_request
                 WHERE org_id = :orgId AND requester_chat_id = :chatId AND status = 'OPEN'
                """)
                .param("orgId", orgId)
                .param("chatId", chatId)
                .query(Long.class)
                .single();
    }

    /** The newest open request from this address that was last added to after the given moment. */
    public Optional<SupportRequest> findOpenFromSince(UUID orgId, String chatId, OffsetDateTime since) {
        return jdbc.sql("SELECT " + COLUMNS + """
                  FROM support_request
                 WHERE org_id = :orgId AND requester_chat_id = :chatId AND status = 'OPEN'
                   AND updated_at >= :since
                 ORDER BY ref_no DESC
                 LIMIT 1
                """)
                .param("orgId", orgId)
                .param("chatId", chatId)
                .param("since", since)
                .query(RequestStore::map)
                .optional();
    }

    /** Replaces the words of a request that is still open: the writer added to it. */
    public boolean rewrite(UUID orgId, UUID id, String body) {
        return jdbc.sql("""
                UPDATE support_request SET body = :body, updated_at = :now
                 WHERE org_id = :orgId AND id = :id AND status = 'OPEN'
                """)
                .param("body", body)
                .param("now", OffsetDateTime.now(clock))
                .param("orgId", orgId)
                .param("id", id)
                .update() == 1;
    }

    private static SupportRequest map(ResultSet rs, int row) throws SQLException {
        return new SupportRequest(
                rs.getObject("id", UUID.class),
                rs.getObject("org_id", UUID.class),
                rs.getLong("ref_no"),
                rs.getObject("requester_person_id", UUID.class),
                rs.getString("requester_chat_id"),
                rs.getString("requester_label"),
                rs.getString("body"),
                SupportRequest.Status.valueOf(rs.getString("status")),
                rs.getObject("task_id", UUID.class));
    }
}
