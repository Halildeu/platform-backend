package com.example.siteops.service;

import com.example.siteops.domain.Task;
import com.example.siteops.domain.TaskKind;
import com.example.siteops.domain.TaskStatus;
import com.example.siteops.domain.TaskTransition;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TaskRepository {

    private static final String COLUMNS = """
            id, org_id, ref_no, kind, title, status, assigner_id, assignee_id,
            closure_approver_id, escalated_from_id, due_date, version
            """;

    private final JdbcClient jdbc;
    private final Clock clock;

    public TaskRepository(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Next human-facing number for the organisation. Call inside a transaction.
     *
     * <p>The counter row is created if missing, then advanced by one UPDATE.
     * Two first assignments for a new organisation cannot both insert: the
     * second waits on the first one's row and then skips its own insert. From
     * there every caller queues on the UPDATE's row lock, so numbers are never
     * handed out twice. (A locking SELECT would not do this: it cannot lock a
     * row that does not exist yet.)
     */
    long nextRefNo(UUID orgId) {
        jdbc.sql("INSERT INTO task_ref_counter (org_id, last_no) VALUES (:orgId, 0) ON CONFLICT DO NOTHING")
                .param("orgId", orgId)
                .update();
        int advanced = jdbc.sql("UPDATE task_ref_counter SET last_no = last_no + 1 WHERE org_id = :orgId")
                .param("orgId", orgId)
                .update();
        if (advanced != 1) {
            throw new IllegalStateException("task number counter missing for organisation");
        }
        return jdbc.sql("SELECT last_no FROM task_ref_counter WHERE org_id = :orgId")
                .param("orgId", orgId)
                .query(Long.class)
                .single();
    }

    void insert(Task task, String description) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        jdbc.sql("""
                INSERT INTO task (id, org_id, ref_no, kind, title, description, status, assigner_id,
                                  assignee_id, closure_approver_id, escalated_from_id, due_date,
                                  version, created_at, updated_at)
                VALUES (:id, :orgId, :refNo, :kind, :title, :description, :status, :assignerId,
                        :assigneeId, :closureApproverId, :escalatedFromId, :dueDate,
                        :version, :now, :now)
                """)
                .param("id", task.id())
                .param("orgId", task.orgId())
                .param("refNo", task.refNo())
                .param("kind", task.kind().name())
                .param("title", task.title())
                .param("description", description)
                .param("status", task.status().name())
                .param("assignerId", task.assignerId())
                .param("assigneeId", task.assigneeId())
                .param("closureApproverId", task.closureApproverId())
                .param("escalatedFromId", task.escalatedFromId())
                .param("dueDate", task.dueDate())
                .param("version", task.version())
                .param("now", now)
                .update();
    }

    public Optional<Task> find(UUID orgId, UUID taskId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM task WHERE org_id = :orgId AND id = :id")
                .param("orgId", orgId)
                .param("id", taskId)
                .query(TaskRepository::map)
                .optional();
    }

    public Optional<Task> findByRefNo(UUID orgId, long refNo) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM task WHERE org_id = :orgId AND ref_no = :refNo")
                .param("orgId", orgId)
                .param("refNo", refNo)
                .query(TaskRepository::map)
                .optional();
    }

    /** Tasks a person currently holds in any of the given statuses, soonest date first. */
    public List<Task> findHeldBy(UUID orgId, UUID assigneeId, Collection<TaskStatus> statuses) {
        if (statuses.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM task
                WHERE org_id = :orgId AND assignee_id = :assigneeId AND status IN (:statuses)
                ORDER BY due_date NULLS LAST, ref_no
                """)
                .param("orgId", orgId)
                .param("assigneeId", assigneeId)
                .param("statuses", statuses.stream().map(Enum::name).toList())
                .query(TaskRepository::map)
                .list();
    }

    /**
     * Writes the new state only if nobody changed the task since it was read.
     *
     * @return false when the stored version no longer matches
     */
    boolean update(Task before, Task after) {
        int rows = jdbc.sql("""
                UPDATE task
                   SET status = :status, assignee_id = :assigneeId,
                       escalated_from_id = :escalatedFromId, due_date = :dueDate,
                       version = :nextVersion, updated_at = :now
                 WHERE org_id = :orgId AND id = :id AND version = :version
                """)
                .param("status", after.status().name())
                .param("assigneeId", after.assigneeId())
                .param("escalatedFromId", after.escalatedFromId())
                .param("dueDate", after.dueDate())
                .param("nextVersion", before.version() + 1)
                .param("now", OffsetDateTime.now(clock))
                .param("orgId", before.orgId())
                .param("id", before.id())
                .param("version", before.version())
                .update();
        return rows == 1;
    }

    UUID insertEvent(TaskTransition t, String note) {
        UUID eventId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO task_event (id, org_id, task_id, event_type, actor_id, from_status,
                                        to_status, reason_code, target_id, due_date, note, created_at)
                VALUES (:id, :orgId, :taskId, :eventType, :actorId, :fromStatus,
                        :toStatus, :reasonCode, :targetId, :dueDate, :note, :now)
                """)
                .param("id", eventId)
                .param("orgId", t.task().orgId())
                .param("taskId", t.task().id())
                .param("eventType", t.eventType().name())
                .param("actorId", t.actorId())
                .param("fromStatus", t.fromStatus() == null ? null : t.fromStatus().name())
                .param("toStatus", t.task().status().name())
                .param("reasonCode", t.reason() == null ? null : t.reason().name())
                .param("targetId", t.targetId())
                .param("dueDate", t.dueDate())
                .param("note", note)
                .param("now", OffsetDateTime.now(clock))
                .update();
        return eventId;
    }

    void insertEvidence(Task task, UUID eventId, EvidenceRef evidence) {
        jdbc.sql("""
                INSERT INTO task_evidence (id, org_id, task_id, event_id, object_key, sha256,
                                           mime_type, size_bytes, created_at)
                VALUES (:id, :orgId, :taskId, :eventId, :objectKey, :sha256,
                        :mimeType, :sizeBytes, :now)
                """)
                .param("id", UUID.randomUUID())
                .param("orgId", task.orgId())
                .param("taskId", task.id())
                .param("eventId", eventId)
                .param("objectKey", evidence.objectKey())
                .param("sha256", evidence.sha256())
                .param("mimeType", evidence.mimeType())
                .param("sizeBytes", evidence.sizeBytes())
                .param("now", OffsetDateTime.now(clock))
                .update();
    }

    private static Task map(ResultSet rs, int row) throws SQLException {
        return new Task(
                rs.getObject("id", UUID.class),
                rs.getObject("org_id", UUID.class),
                rs.getLong("ref_no"),
                TaskKind.valueOf(rs.getString("kind")),
                rs.getString("title"),
                TaskStatus.valueOf(rs.getString("status")),
                rs.getObject("assigner_id", UUID.class),
                rs.getObject("assignee_id", UUID.class),
                rs.getObject("closure_approver_id", UUID.class),
                rs.getObject("escalated_from_id", UUID.class),
                rs.getObject("due_date", LocalDate.class),
                rs.getLong("version"));
    }
}
