package com.example.siteops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.siteops.domain.ReasonCode;
import com.example.siteops.domain.Task;
import com.example.siteops.domain.TaskCommand;
import com.example.siteops.domain.TaskKind;
import com.example.siteops.domain.TaskRuleViolation;
import com.example.siteops.domain.TaskStatus;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The storage contract, written once and run against every engine the service
 * meets: H2 for a fast local run, PostgreSQL for what production does. A
 * behaviour that differs between the two fails one of the subclasses.
 */
@SpringBootTest
abstract class AbstractTaskServiceIntegrationTest {

    private static final EvidenceRef PHOTO = new EvidenceRef(
            "evidence/2027/01/kolon.jpg", "a".repeat(64), "image/jpeg", 184_320);

    @Autowired
    private TaskService service;
    @Autowired
    private TaskRepository tasks;
    @Autowired
    private PersonDirectory people;
    @Autowired
    private JdbcClient jdbc;

    private UUID org;
    private Person director;
    private Person chief;
    private Person engineer;
    private Person foreman;
    private LocalDate due;

    @BeforeEach
    void setUp() {
        org = UUID.randomUUID();
        director = people.add(org, "Proje Müdürü", "+90 532 000 00 01", null);
        chief = people.add(org, "Şantiye Şefi", "+90 532 000 00 02", director.id());
        engineer = people.add(org, "Saha Mühendisi", "+90 532 000 00 03", chief.id());
        foreman = people.add(org, "Formen", "+90 532 000 00 04", engineer.id());
        due = service.today().plusDays(4);
    }

    private List<String> eventTypes(Task task) {
        return jdbc.sql("SELECT event_type FROM task_event WHERE task_id = :id ORDER BY created_at, id")
                .param("id", task.id())
                .query(String.class)
                .list();
    }

    @Test
    void aTaskRunsFromAssignmentToClosureAndLeavesItsHistory() {
        Task task = service.assign(org, TaskKind.TASK, "C Blok 2. kat kolon kalıbı", null,
                director.id(), engineer.id(), chief.id());
        assertThat(task.status()).isEqualTo(TaskStatus.ASSIGNED);
        assertThat(task.refNo()).isEqualTo(1);

        task = service.apply(org, task.id(), new TaskCommand.Accept(engineer.id(), due));
        assertThat(task.status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(task.dueDate()).isEqualTo(due);

        task = service.reportDone(org, task.id(), engineer.id(), List.of(PHOTO));
        assertThat(task.status()).isEqualTo(TaskStatus.DONE_REPORTED);

        task = service.apply(org, task.id(), new TaskCommand.ApproveReview(director.id()));
        assertThat(task.status()).isEqualTo(TaskStatus.CLOSURE_PENDING);

        task = service.apply(org, task.id(), new TaskCommand.ApproveClosure(chief.id()));
        assertThat(task.status()).isEqualTo(TaskStatus.CLOSED);
        assertThat(task.version()).isEqualTo(4);

        assertThat(eventTypes(task)).containsExactlyInAnyOrder(
                "ASSIGNED", "ACCEPTED", "DONE_REPORTED", "REVIEW_APPROVED", "CLOSURE_APPROVED");
        assertThat(jdbc.sql("SELECT object_key FROM task_evidence WHERE task_id = :id")
                .param("id", task.id()).query(String.class).list())
                .containsExactly(PHOTO.objectKey());
    }

    @Test
    void taskNumbersCountUpPerOrganisation() {
        Task first = service.assign(org, TaskKind.TASK, "İlk iş", null, director.id(), engineer.id(), null);
        Task second = service.assign(org, TaskKind.NCR, "İkinci iş", null, director.id(), engineer.id(), null);

        UUID otherOrg = UUID.randomUUID();
        Person a = people.add(otherOrg, "Başka Müdür", "+90 533 000 00 01", null);
        Person b = people.add(otherOrg, "Başka Mühendis", "+90 533 000 00 02", a.id());
        Task elsewhere = service.assign(otherOrg, TaskKind.TASK, "Başka şantiye", null, a.id(), b.id(), null);

        assertThat(first.refNo()).isEqualTo(1);
        assertThat(second.refNo()).isEqualTo(2);
        assertThat(elsewhere.refNo()).as("each organisation has its own numbering").isEqualTo(1);
        assertThat(tasks.findByRefNo(org, 2)).map(Task::id).contains(second.id());
    }

    @Test
    void handingUpSendsTheTaskToTheSuperiorFromTheDirectory() {
        Task task = service.assign(org, TaskKind.TASK, "Perde beton dökümü", null,
                director.id(), foreman.id(), null);
        service.apply(org, task.id(), new TaskCommand.Accept(foreman.id(), due));

        task = service.escalate(org, task.id(), foreman.id(), ReasonCode.NO_MATERIAL_OR_EQUIPMENT);
        assertThat(task.status()).isEqualTo(TaskStatus.ESCALATED);
        assertThat(task.assigneeId()).isEqualTo(engineer.id());
        assertThat(task.escalatedFromId()).isEqualTo(foreman.id());

        task = service.escalate(org, task.id(), engineer.id(), ReasonCode.NEEDS_SUPPORT);
        assertThat(task.assigneeId()).isEqualTo(chief.id());
        assertThat(task.escalatedFromId()).isEqualTo(foreman.id());

        LocalDate later = due.plusDays(7);
        task = service.apply(org, task.id(), new TaskCommand.ExtendDue(chief.id(), later));
        assertThat(task.status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(task.assigneeId()).as("back with the person who first handed it up").isEqualTo(foreman.id());
        assertThat(task.dueDate()).isEqualTo(later);

        assertThat(jdbc.sql("SELECT reason_code FROM task_event WHERE task_id = :id AND event_type = 'ESCALATED' ORDER BY created_at, id")
                .param("id", task.id()).query(String.class).list())
                .containsExactlyInAnyOrder("NO_MATERIAL_OR_EQUIPMENT", "NEEDS_SUPPORT");
    }

    @Test
    void thePersonAtTheTopHasNobodyToHandUpTo() {
        Task task = service.assign(org, TaskKind.TASK, "Ruhsat yazışması", null,
                director.id(), director.id(), null);
        UUID id = task.id();

        assertThatThrownBy(() -> service.escalate(org, id, director.id(), ReasonCode.NO_TIME))
                .isInstanceOfSatisfying(TaskRuleViolation.class,
                        v -> assertThat(v.code()).isEqualTo(TaskRuleViolation.Code.NO_SUPERIOR));
        assertThat(tasks.find(org, id)).map(Task::status).contains(TaskStatus.ASSIGNED);
    }

    @Test
    void aRefusedCommandChangesNothingAndWritesNoHistory() {
        Task task = service.assign(org, TaskKind.TASK, "İskele kontrolü", null,
                director.id(), engineer.id(), null);
        UUID id = task.id();

        assertThatThrownBy(() -> service.reportDone(org, id, engineer.id(), List.of(PHOTO)))
                .isInstanceOf(TaskRuleViolation.class);

        assertThat(tasks.find(org, id)).map(Task::version).contains(0L);
        assertThat(eventTypes(task)).containsExactly("ASSIGNED");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM task_evidence WHERE task_id = :id")
                .param("id", id).query(Long.class).single()).isZero();
    }

    @Test
    void theCallerCannotChooseWhoReceivesAHandedUpTask() {
        Task task = service.assign(org, TaskKind.TASK, "Kalıp sökümü", null,
                director.id(), foreman.id(), null);
        UUID id = task.id();

        assertThatThrownBy(() -> service.apply(org, id,
                new TaskCommand.Escalate(foreman.id(), ReasonCode.NO_TIME, director.id())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.apply(org, id, new TaskCommand.ReportDone(foreman.id(), 5)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTaskIsInvisibleFromAnotherOrganisation() {
        Task task = service.assign(org, TaskKind.TASK, "Zemin etüdü", null,
                director.id(), engineer.id(), null);
        UUID otherOrg = UUID.randomUUID();
        UUID id = task.id();

        assertThat(tasks.find(otherOrg, id)).isEmpty();
        assertThatThrownBy(() -> service.apply(otherOrg, id, new TaskCommand.Accept(engineer.id(), due)))
                .isInstanceOf(TaskNotFoundException.class);
    }

    @Test
    void aTaskCannotBeGivenToSomeoneOutsideTheDirectory() {
        UUID outsider = UUID.randomUUID();

        assertThatThrownBy(() -> service.assign(org, TaskKind.TASK, "Şap dökümü", null,
                director.id(), outsider, null))
                .isInstanceOf(IllegalArgumentException.class);

        Task task = service.assign(org, TaskKind.TASK, "Şap dökümü", null,
                director.id(), engineer.id(), null);
        UUID id = task.id();
        service.apply(org, id, new TaskCommand.Reject(engineer.id(), ReasonCode.NOT_MY_SCOPE));
        assertThatThrownBy(() -> service.apply(org, id, new TaskCommand.Reassign(director.id(), outsider)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aWriteBasedOnAStaleReadIsRefused() {
        Task stale = service.assign(org, TaskKind.TASK, "Tesisat testi", null,
                director.id(), engineer.id(), null);
        Task current = service.apply(org, stale.id(), new TaskCommand.Accept(engineer.id(), due));

        assertThat(tasks.update(stale, current)).as("version 0 was already replaced").isFalse();
        assertThat(tasks.update(current, current)).isTrue();
    }

    @Test
    void firstTasksOfANewOrganisationAssignedAtOnceAllGetTheirOwnNumber() throws Exception {
        int callers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Task>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                String title = "Eşzamanlı iş " + i;
                results.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return service.assign(org, TaskKind.TASK, title, null, director.id(), engineer.id(), null);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            List<Long> numbers = new ArrayList<>();
            for (Future<Task> result : results) {
                numbers.add(result.get(30, TimeUnit.SECONDS).refNo());
            }
            assertThat(numbers).as("nobody fails, nobody shares a number")
                    .containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.sql("SELECT COUNT(*) FROM task WHERE org_id = :org")
                .param("org", org).query(Long.class).single()).isEqualTo(8);
    }

    @Test
    void aSuperiorFromAnotherOrganisationIsRefused() {
        UUID otherOrg = UUID.randomUUID();
        Person outsideManager = people.add(otherOrg, "Başka Şirket Müdürü", "+90 534 000 00 01", null);

        assertThatThrownBy(() -> people.add(org, "Yeni Usta", "+90 532 000 00 09", outsideManager.id()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(people.findByPhone(org, "+90 532 000 00 09")).isEmpty();
    }

    @Test
    void theDatabaseItselfRefusesReferencesAcrossOrganisations() {
        UUID otherOrg = UUID.randomUUID();
        Person outsider = people.add(otherOrg, "Başka Şirket Mühendisi", "+90 534 000 00 02", null);
        Task task = service.assign(org, TaskKind.TASK, "Hafriyat", null, director.id(), engineer.id(), null);

        // Going around the service on purpose: these are the writes a bug would make.
        assertThatThrownBy(() -> jdbc.sql("UPDATE person SET manager_id = :m WHERE id = :id")
                .param("m", outsider.id()).param("id", foreman.id()).update())
                .as("superior from another organisation")
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE task SET assignee_id = :a WHERE id = :id")
                .param("a", outsider.id()).param("id", task.id()).update())
                .as("holder from another organisation")
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO task_event (id, org_id, task_id, event_type, actor_id, to_status, created_at)
                VALUES (:id, :org, :task, 'ACCEPTED', :actor, 'ACCEPTED', CURRENT_TIMESTAMP)
                """)
                .param("id", UUID.randomUUID()).param("org", otherOrg)
                .param("task", task.id()).param("actor", outsider.id()).update())
                .as("history written under another organisation")
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(tasks.find(org, task.id())).map(Task::assigneeId).contains(engineer.id());
    }

    @Test
    void handingUpSkipsASuperiorWhoHasLeft() {
        Task task = service.assign(org, TaskKind.TASK, "Sıva", null, director.id(), foreman.id(), null);
        people.setActive(org, engineer.id(), false);

        Task escalated = service.escalate(org, task.id(), foreman.id(), ReasonCode.NO_TIME);

        assertThat(escalated.assigneeId()).as("next active person up the chain").isEqualTo(chief.id());
    }

    @Test
    void aLoopInTheChainMeansNobodyIsAbove() {
        // director -> nobody today; bend the chain into a loop by hand:
        // director reports to chief, chief (who has left) reports to director.
        people.setActive(org, chief.id(), false);
        jdbc.sql("UPDATE person SET manager_id = :m WHERE id = :id")
                .param("m", chief.id()).param("id", director.id()).update();

        assertThat(people.findActiveSuperior(org, director.id()))
                .as("a person is never their own superior").isEmpty();

        Task task = service.assign(org, TaskKind.TASK, "İhale dosyası", null,
                director.id(), director.id(), null);
        UUID id = task.id();
        assertThatThrownBy(() -> service.escalate(org, id, director.id(), ReasonCode.NO_TIME))
                .isInstanceOfSatisfying(TaskRuleViolation.class,
                        v -> assertThat(v.code()).isEqualTo(TaskRuleViolation.Code.NO_SUPERIOR));

        // Still finds a real superior from below the loop, and does not spin.
        assertThat(people.findActiveSuperior(org, engineer.id())).map(Person::id).contains(director.id());
    }

    @Test
    void oneMessageIsEitherProofOfAReportOrAPictureOfTheWorkNeverBoth() {
        Task task = service.assign(org, TaskKind.TASK, "Perde betonu", null, director.id(), engineer.id(), null);
        service.apply(org, task.id(), new TaskCommand.Accept(engineer.id(), due));
        String id = UUID.randomUUID().toString();
        MessageEvidence proof = new MessageEvidence("WHATSAPP", "false_x_" + id, "image/jpeg");
        MessageEvidence shown = new MessageEvidence("WHATSAPP", "false_y_" + id, "image/jpeg");

        assertThat(service.addGuidePictures(org, task.id(), director.id(), List.of(shown), "sol köşe")).isEqualTo(1);
        // The same message again shows nothing new.
        assertThat(service.addGuidePictures(org, task.id(), engineer.id(), List.of(shown), null)).isZero();

        service.reportDoneWithMessages(org, task.id(), engineer.id(), List.of(proof));
        assertThat(service.addGuidePictures(org, task.id(), director.id(), List.of(proof), null)).isZero();

        assertThat(tasks.countGuidePictures(org, task.id())).isEqualTo(1);
        assertThat(tasks.countEvidence(org, task.id())).isEqualTo(1);
        // Somebody the task does not belong to, and a task from another site, are refused.
        assertThatThrownBy(() -> service.addGuidePictures(org, task.id(), foreman.id(), List.of(shown), null))
                .isInstanceOf(TaskRuleViolation.class);
        assertThatThrownBy(() -> service.addGuidePictures(UUID.randomUUID(), task.id(), director.id(),
                List.of(shown), null)).isInstanceOf(TaskNotFoundException.class);
    }

    @Test
    void aTaskIsOpenedForAnotherOnlyByItsPeopleWhileItIsOpenAndOneStepDeep() {
        Task job = service.assign(org, TaskKind.TASK, "Karot alımı", null, director.id(), engineer.id(), null);

        Task linked = service.assignLinked(org, job.id(), TaskKind.TASK, "Makine kiralama", engineer.id(),
                foreman.id(), null);

        assertThat(tasks.findParent(org, linked.id())).map(Task::id).contains(job.id());
        assertThat(tasks.findParent(org, job.id())).isEmpty();
        assertThat(tasks.findLinked(org, job.id())).extracting(Task::id).containsExactly(linked.id());
        long before = jdbc.sql("SELECT COUNT(*) FROM task WHERE org_id = :org").param("org", org)
                .query(Long.class).single();
        // Somebody the job does not belong to.
        assertThatThrownBy(() -> service.assignLinked(org, job.id(), TaskKind.TASK, "Başka", foreman.id(),
                engineer.id(), null)).isInstanceOf(TaskRuleViolation.class);
        // One step deep.
        assertThatThrownBy(() -> service.assignLinked(org, linked.id(), TaskKind.TASK, "Başka", engineer.id(),
                foreman.id(), null)).isInstanceOf(IllegalArgumentException.class);
        // Another site's task.
        assertThatThrownBy(() -> service.assignLinked(UUID.randomUUID(), job.id(), TaskKind.TASK, "Başka",
                director.id(), engineer.id(), null)).isInstanceOf(TaskNotFoundException.class);
        // A job that is over.
        service.apply(org, job.id(), new TaskCommand.Reject(engineer.id(), ReasonCode.NO_TIME));
        service.apply(org, job.id(), new TaskCommand.Cancel(director.id(), ReasonCode.NO_LONGER_NEEDED));
        assertThatThrownBy(() -> service.assignLinked(org, job.id(), TaskKind.TASK, "Başka", director.id(),
                engineer.id(), null)).isInstanceOf(TaskRuleViolation.class);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM task WHERE org_id = :org").param("org", org)
                .query(Long.class).single()).isEqualTo(before);
        // The database itself refuses a task tied to itself.
        assertThatThrownBy(() -> jdbc.sql("UPDATE task SET parent_id = id WHERE id = :id").param("id", linked.id())
                .update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void grantingMoreTimeCannotShortenTheDate() {
        Task task = service.assign(org, TaskKind.TASK, "Çatı izolasyonu", null,
                director.id(), foreman.id(), null);
        UUID id = task.id();
        service.apply(org, id, new TaskCommand.Accept(foreman.id(), due));
        service.escalate(org, id, foreman.id(), ReasonCode.NO_TIME);

        assertThatThrownBy(() -> service.apply(org, id,
                new TaskCommand.ExtendDue(engineer.id(), due.minusDays(1))))
                .isInstanceOfSatisfying(TaskRuleViolation.class,
                        v -> assertThat(v.code()).isEqualTo(TaskRuleViolation.Code.DUE_DATE_NOT_LATER));
        assertThat(tasks.find(org, id)).map(Task::status).contains(TaskStatus.ESCALATED);
        assertThat(tasks.find(org, id)).map(Task::dueDate).contains(due);
    }

    @Test
    void openTasksOfAPersonComeSoonestFirst() {
        Task later = service.assign(org, TaskKind.TASK, "Sonraki", null, director.id(), engineer.id(), null);
        Task sooner = service.assign(org, TaskKind.TASK, "Önceki", null, director.id(), engineer.id(), null);
        Task undated = service.assign(org, TaskKind.TASK, "Tarihsiz", null, director.id(), engineer.id(), null);
        service.apply(org, later.id(), new TaskCommand.Accept(engineer.id(), due.plusDays(5)));
        service.apply(org, sooner.id(), new TaskCommand.Accept(engineer.id(), due));

        List<Task> held = tasks.findHeldBy(org, engineer.id(),
                List.of(TaskStatus.ASSIGNED, TaskStatus.ACCEPTED));

        assertThat(held).extracting(Task::id).containsExactly(sooner.id(), later.id(), undated.id());
        assertThat(tasks.findHeldBy(org, director.id(), List.of(TaskStatus.ASSIGNED))).isEmpty();
    }
}
