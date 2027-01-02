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

    /** Completion reports waiting for this person's review, oldest number first. */
    public List<Task> findAwaitingReviewBy(UUID orgId, UUID assignerId) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM task
                WHERE org_id = :orgId AND assigner_id = :personId AND status = 'DONE_REPORTED'
                ORDER BY ref_no
                """)
                .param("orgId", orgId)
                .param("personId", assignerId)
                .query(TaskRepository::map)
                .list();
    }

    /** Reviewed tasks waiting for this person's closing sign-off. */
    public List<Task> findAwaitingClosureBy(UUID orgId, UUID approverId) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM task
                WHERE org_id = :orgId AND closure_approver_id = :personId AND status = 'CLOSURE_PENDING'
                ORDER BY ref_no
                """)
                .param("orgId", orgId)
                .param("personId", approverId)
                .query(TaskRepository::map)
                .list();
    }

    /** Tasks this person handed out that the holder declined; theirs to give to someone else or withdraw. */
    public List<Task> findDeclinedAssignedBy(UUID orgId, UUID assignerId) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM task
                WHERE org_id = :orgId AND assigner_id = :personId AND status = 'REJECTED'
                ORDER BY ref_no
                """)
                .param("orgId", orgId)
                .param("personId", assignerId)
                .query(TaskRepository::map)
                .list();
    }

    /** Every record of one kind that is not over yet, oldest number first. */
    public List<Task> findOpenOfKind(UUID orgId, TaskKind kind) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM task
                WHERE org_id = :orgId AND kind = :kind AND status NOT IN ('CLOSED', 'CANCELLED')
                ORDER BY ref_no
                """)
                .param("orgId", orgId)
                .param("kind", kind.name())
                .query(TaskRepository::map)
                .list();
    }

    /** Tasks this person handed out that stand in one of the given states, oldest number first. */
    public List<Task> findGivenBy(UUID orgId, UUID assignerId, Collection<TaskStatus> statuses) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM task
                WHERE org_id = :orgId AND assigner_id = :personId AND status IN (:statuses)
                ORDER BY ref_no
                """)
                .param("orgId", orgId)
                .param("personId", assignerId)
                .param("statuses", statuses.stream().map(Enum::name).toList())
                .query(TaskRepository::map)
                .list();
    }

    /** Everybody with something waiting on them, for the morning summary. */
    public List<UUID> findPeopleWithOpenWork(UUID orgId) {
        return jdbc.sql("""
                SELECT assignee_id FROM task
                 WHERE org_id = :orgId AND status IN ('ASSIGNED', 'ACCEPTED', 'RETURNED', 'ESCALATED')
                UNION
                SELECT assigner_id FROM task
                 WHERE org_id = :orgId AND status IN ('DONE_REPORTED', 'REJECTED')
                UNION
                SELECT closure_approver_id FROM task
                 WHERE org_id = :orgId AND status = 'CLOSURE_PENDING' AND closure_approver_id IS NOT NULL
                """)
                .param("orgId", orgId)
                .query((rs, row) -> rs.getObject(1, UUID.class))
                .list();
    }

    /**
     * The latest completion report of a task: its history row, and who filed it.
     * Empty when the task has never been reported done.
     */
    public Optional<DoneReport> findLatestDoneReport(UUID orgId, UUID taskId, UUID actorId) {
        return jdbc.sql("""
                SELECT id, created_at FROM task_event
                 WHERE org_id = :orgId AND task_id = :taskId AND actor_id = :actorId
                   AND event_type = 'DONE_REPORTED'
                 ORDER BY created_at DESC, id DESC
                 LIMIT 1
                """)
                .param("orgId", orgId)
                .param("taskId", taskId)
                .param("actorId", actorId)
                .query((rs, row) -> new DoneReport(
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, OffsetDateTime.class).toInstant()))
                .optional();
    }

    /** A filed completion report: its history row and when it was filed. */
    public record DoneReport(UUID eventId, java.time.Instant at) {
    }

    /** How many photos or files back the task's reports, whichever way they were stored. */
    public int countEvidence(UUID orgId, UUID taskId) {
        return jdbc.sql("""
                SELECT (SELECT COUNT(*) FROM task_evidence WHERE org_id = :orgId AND task_id = :taskId)
                     + (SELECT COUNT(*) FROM task_message_evidence WHERE org_id = :orgId AND task_id = :taskId)
                """)
                .param("orgId", orgId)
                .param("taskId", taskId)
                .query(Integer.class)
                .single();
    }

    /**
     * Records a chat message as evidence of a report.
     *
     * @return false when that message already backs a report
     */
    boolean insertMessageEvidence(Task task, UUID eventId, MessageEvidence evidence) {
        return jdbc.sql("""
                INSERT INTO task_message_evidence (id, org_id, task_id, event_id, channel,
                                                   provider_message_id, mime_type, created_at)
                VALUES (:id, :orgId, :taskId, :eventId, :channel, :providerMessageId, :mimeType, :now)
                ON CONFLICT DO NOTHING
                """)
                .param("id", UUID.randomUUID())
                .param("orgId", task.orgId())
                .param("taskId", task.id())
                .param("eventId", eventId)
                .param("channel", evidence.channel())
                .param("providerMessageId", evidence.providerMessageId())
                .param("mimeType", evidence.mimeType())
                .param("now", OffsetDateTime.now(clock))
                .update() == 1;
    }

    /** Says which task this one was opened for. */
    void setParent(Task child, UUID parentId) {
        jdbc.sql("UPDATE task SET parent_id = :parentId WHERE org_id = :orgId AND id = :id")
                .param("parentId", parentId)
                .param("orgId", child.orgId())
                .param("id", child.id())
                .update();
    }

    /** The task this one was opened for, if any. */
    public Optional<Task> findParent(UUID orgId, UUID taskId) {
        return jdbc.sql("SELECT parent_id FROM task WHERE org_id = :orgId AND id = :id AND parent_id IS NOT NULL")
                .param("orgId", orgId)
                .param("id", taskId)
                .query(UUID.class)
                .optional()
                .flatMap(parentId -> find(orgId, parentId));
    }

    /** The tasks opened for this one, oldest number first. */
    public List<Task> findLinked(UUID orgId, UUID parentId) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM task
                WHERE org_id = :orgId AND parent_id = :parentId
                ORDER BY ref_no
                """)
                .param("orgId", orgId)
                .param("parentId", parentId)
                .query(TaskRepository::map)
                .list();
    }

    /** How many pictures were put on the task to show what is to be done. */
    public int countGuidePictures(UUID orgId, UUID taskId) {
        return jdbc.sql("SELECT COUNT(*) FROM task_guide_picture WHERE org_id = :orgId AND task_id = :taskId")
                .param("orgId", orgId)
                .param("taskId", taskId)
                .query(Integer.class)
                .single();
    }

    /**
     * Puts a chat message's picture on a task as a picture that shows the work.
     *
     * @return false when that message is on this task already, or backs a report
     */
    boolean insertGuidePicture(Task task, UUID addedBy, MessageEvidence picture, String note) {
        boolean backsAReport = jdbc.sql("""
                SELECT COUNT(*) FROM task_message_evidence
                 WHERE channel = :channel AND provider_message_id = :providerMessageId
                """)
                .param("channel", picture.channel())
                .param("providerMessageId", picture.providerMessageId())
                .query(Integer.class)
                .single() > 0;
        if (backsAReport) {
            return false;
        }
        return jdbc.sql("""
                INSERT INTO task_guide_picture (id, org_id, task_id, added_by, channel,
                                                provider_message_id, mime_type, note, created_at)
                VALUES (:id, :orgId, :taskId, :addedBy, :channel, :providerMessageId, :mimeType, :note, :now)
                ON CONFLICT DO NOTHING
                """)
                .param("id", UUID.randomUUID())
                .param("orgId", task.orgId())
                .param("taskId", task.id())
                .param("addedBy", addedBy)
                .param("channel", picture.channel())
                .param("providerMessageId", picture.providerMessageId())
                .param("mimeType", picture.mimeType())
                .param("note", note)
                .param("now", OffsetDateTime.now(clock))
                .update() == 1;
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
