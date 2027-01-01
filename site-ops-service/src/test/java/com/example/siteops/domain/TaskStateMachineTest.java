package com.example.siteops.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.siteops.domain.TaskRuleViolation.Code;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class TaskStateMachineTest {

    private static final LocalDate TODAY = LocalDate.of(2027, 1, 4);
    private static final LocalDate FRIDAY = LocalDate.of(2027, 1, 8);

    private final UUID assigner = UUID.randomUUID();
    private final UUID holder = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();
    private final UUID director = UUID.randomUUID();
    private final UUID approver = UUID.randomUUID();
    private final UUID stranger = UUID.randomUUID();

    private final TaskStateMachine rules = new TaskStateMachine();

    private Task task(TaskStatus status) {
        return task(status, holder, null, null, status == TaskStatus.ACCEPTED ? FRIDAY : null);
    }

    private Task task(TaskStatus status, UUID assignee, UUID closureApprover, UUID escalatedFrom, LocalDate due) {
        return new Task(UUID.randomUUID(), UUID.randomUUID(), 12, TaskKind.TASK, "C Blok 2. kat kolon kalıbı",
                status, assigner, assignee, closureApprover, escalatedFrom, due, 3);
    }

    private void refused(Task task, TaskCommand command, Code expected) {
        assertThatThrownBy(() -> rules.apply(task, command, TODAY))
                .isInstanceOfSatisfying(TaskRuleViolation.class, v -> assertThat(v.code()).isEqualTo(expected));
    }

    @Nested
    class AcceptAndDecline {

        @Test
        void holderAcceptsWithADate() {
            TaskTransition t = rules.apply(task(TaskStatus.ASSIGNED), new TaskCommand.Accept(holder, FRIDAY), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.ACCEPTED);
            assertThat(t.task().dueDate()).isEqualTo(FRIDAY);
            assertThat(t.eventType()).isEqualTo(TaskEventType.ACCEPTED);
            assertThat(t.fromStatus()).isEqualTo(TaskStatus.ASSIGNED);
            assertThat(t.dueDate()).isEqualTo(FRIDAY);
        }

        @Test
        void acceptingForTodayIsAllowed() {
            TaskTransition t = rules.apply(task(TaskStatus.ASSIGNED), new TaskCommand.Accept(holder, TODAY), TODAY);
            assertThat(t.task().dueDate()).isEqualTo(TODAY);
        }

        @Test
        void acceptWithoutADateIsRefused() {
            refused(task(TaskStatus.ASSIGNED), new TaskCommand.Accept(holder, null), Code.DUE_DATE_REQUIRED);
        }

        @Test
        void acceptWithAPastDateIsRefused() {
            refused(task(TaskStatus.ASSIGNED), new TaskCommand.Accept(holder, TODAY.minusDays(1)), Code.DUE_DATE_IN_PAST);
        }

        @Test
        void somebodyElseCannotAcceptForTheHolder() {
            refused(task(TaskStatus.ASSIGNED), new TaskCommand.Accept(assigner, FRIDAY), Code.NOT_ALLOWED);
            refused(task(TaskStatus.ASSIGNED), new TaskCommand.Accept(stranger, FRIDAY), Code.NOT_ALLOWED);
        }

        @Test
        void anAcceptedTaskCannotBeAcceptedAgain() {
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.Accept(holder, FRIDAY), Code.WRONG_STATUS);
        }

        @Test
        void holderDeclinesWithACatalogueReason() {
            TaskTransition t = rules.apply(task(TaskStatus.ASSIGNED),
                    new TaskCommand.Reject(holder, ReasonCode.NOT_MY_SCOPE), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.REJECTED);
            assertThat(t.task().assigneeId()).isEqualTo(holder);
            assertThat(t.reason()).isEqualTo(ReasonCode.NOT_MY_SCOPE);
        }

        @Test
        void declineNeedsAReasonOfTheRightKind() {
            refused(task(TaskStatus.ASSIGNED), new TaskCommand.Reject(holder, null), Code.REASON_REQUIRED);
            refused(task(TaskStatus.ASSIGNED), new TaskCommand.Reject(holder, ReasonCode.DUPLICATE),
                    Code.REASON_NOT_APPLICABLE);
        }

        @Test
        void aTaskAlreadyAcceptedCannotBeDeclined() {
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.Reject(holder, ReasonCode.NO_TIME), Code.WRONG_STATUS);
        }
    }

    @Nested
    class CompletionAndReview {

        @Test
        void holderReportsDoneWithEvidence() {
            TaskTransition t = rules.apply(task(TaskStatus.ACCEPTED), new TaskCommand.ReportDone(holder, 2), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.DONE_REPORTED);
            assertThat(t.task().dueDate()).isEqualTo(FRIDAY);
        }

        @Test
        void reportingDoneWithoutEvidenceIsRefused() {
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.ReportDone(holder, 0), Code.EVIDENCE_REQUIRED);
        }

        @Test
        void aTaskNobodyAcceptedCannotBeReportedDone() {
            refused(task(TaskStatus.ASSIGNED), new TaskCommand.ReportDone(holder, 1), Code.WRONG_STATUS);
        }

        @Test
        void onlyTheHolderReportsDone() {
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.ReportDone(assigner, 1), Code.NOT_ALLOWED);
        }

        @Test
        void reviewApprovalClosesWhenNoSecondSignOffIsSet() {
            TaskTransition t = rules.apply(task(TaskStatus.DONE_REPORTED), new TaskCommand.ApproveReview(assigner), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.CLOSED);
            assertThat(t.targetId()).isNull();
        }

        @Test
        void reviewApprovalGoesToTheClosureApproverWhenOneIsSet() {
            Task reported = task(TaskStatus.DONE_REPORTED, holder, approver, null, FRIDAY);

            TaskTransition t = rules.apply(reported, new TaskCommand.ApproveReview(assigner), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.CLOSURE_PENDING);
            assertThat(t.targetId()).isEqualTo(approver);
        }

        @Test
        void assignerNamedAsOwnClosureApproverDoesNotSignTwice() {
            Task reported = task(TaskStatus.DONE_REPORTED, holder, assigner, null, FRIDAY);

            TaskTransition t = rules.apply(reported, new TaskCommand.ApproveReview(assigner), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.CLOSED);
        }

        @Test
        void theHolderCannotApproveTheirOwnReport() {
            refused(task(TaskStatus.DONE_REPORTED), new TaskCommand.ApproveReview(holder), Code.NOT_ALLOWED);
        }

        @Test
        void reviewerSendsItBackAndTheHolderReportsAgain() {
            TaskTransition back = rules.apply(task(TaskStatus.DONE_REPORTED),
                    new TaskCommand.ReturnForRework(assigner, ReasonCode.EVIDENCE_INSUFFICIENT), TODAY);
            assertThat(back.task().status()).isEqualTo(TaskStatus.RETURNED);
            assertThat(back.targetId()).isEqualTo(holder);

            TaskTransition again = rules.apply(back.task(), new TaskCommand.ReportDone(holder, 1), TODAY);
            assertThat(again.task().status()).isEqualTo(TaskStatus.DONE_REPORTED);
        }

        @Test
        void sendingBackNeedsAReworkReason() {
            refused(task(TaskStatus.DONE_REPORTED), new TaskCommand.ReturnForRework(assigner, ReasonCode.NO_TIME),
                    Code.REASON_NOT_APPLICABLE);
        }

        @Test
        void closureApproverGivesTheLastSignOff() {
            Task pending = task(TaskStatus.CLOSURE_PENDING, holder, approver, null, FRIDAY);

            assertThat(rules.apply(pending, new TaskCommand.ApproveClosure(approver), TODAY).task().status())
                    .isEqualTo(TaskStatus.CLOSED);
            refused(pending, new TaskCommand.ApproveClosure(assigner), Code.NOT_ALLOWED);
        }

        @Test
        void closureApproverCanSendItBackToTheHolder() {
            Task pending = task(TaskStatus.CLOSURE_PENDING, holder, approver, null, FRIDAY);

            TaskTransition t = rules.apply(pending,
                    new TaskCommand.RejectClosure(approver, ReasonCode.QUALITY_NOT_ACCEPTABLE), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.RETURNED);
            assertThat(t.task().assigneeId()).isEqualTo(holder);
        }

        @Test
        void closureCannotBeApprovedBeforeReview() {
            Task reported = task(TaskStatus.DONE_REPORTED, holder, approver, null, FRIDAY);
            refused(reported, new TaskCommand.ApproveClosure(approver), Code.WRONG_STATUS);
        }
    }

    @Nested
    class HandingUp {

        @Test
        void holderHandsTheTaskUpToTheirSuperior() {
            TaskTransition t = rules.apply(task(TaskStatus.ACCEPTED),
                    new TaskCommand.Escalate(holder, ReasonCode.NO_TIME, manager), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.ESCALATED);
            assertThat(t.task().assigneeId()).isEqualTo(manager);
            assertThat(t.task().escalatedFromId()).isEqualTo(holder);
            assertThat(t.task().dueDate()).as("the superior still sees the original date").isEqualTo(FRIDAY);
            assertThat(t.targetId()).isEqualTo(manager);
            assertThat(t.reason()).isEqualTo(ReasonCode.NO_TIME);
        }

        @Test
        void aTaskCanBeHandedUpBeforeItWasAccepted() {
            TaskTransition t = rules.apply(task(TaskStatus.ASSIGNED),
                    new TaskCommand.Escalate(holder, ReasonCode.NO_AUTHORITY, manager), TODAY);
            assertThat(t.task().status()).isEqualTo(TaskStatus.ESCALATED);
        }

        @Test
        void theSuperiorCanHandItFurtherUpAndTheOriginIsKept() {
            Task escalated = task(TaskStatus.ESCALATED, manager, null, holder, FRIDAY);

            TaskTransition t = rules.apply(escalated,
                    new TaskCommand.Escalate(manager, ReasonCode.NEEDS_SUPPORT, director), TODAY);

            assertThat(t.task().assigneeId()).isEqualTo(director);
            assertThat(t.task().escalatedFromId())
                    .as("origin stays the person who first could not do it").isEqualTo(holder);
        }

        @Test
        void handingUpWithNobodyAboveIsRefused() {
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.Escalate(holder, ReasonCode.NO_TIME, null),
                    Code.NO_SUPERIOR);
        }

        @Test
        void handingUpToOneselfIsRefused() {
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.Escalate(holder, ReasonCode.NO_TIME, holder),
                    Code.TARGET_SAME_PERSON);
        }

        @Test
        void handingUpNeedsAReason() {
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.Escalate(holder, null, manager), Code.REASON_REQUIRED);
        }

        @Test
        void aReportedTaskCannotBeHandedUp() {
            refused(task(TaskStatus.DONE_REPORTED), new TaskCommand.Escalate(holder, ReasonCode.NO_TIME, manager),
                    Code.WRONG_STATUS);
        }

        @Test
        void superiorTakesTheTaskOver() {
            Task escalated = task(TaskStatus.ESCALATED, manager, null, holder, FRIDAY);

            TaskTransition t = rules.apply(escalated, new TaskCommand.TakeOver(manager, FRIDAY.plusDays(3)), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.ACCEPTED);
            assertThat(t.task().assigneeId()).isEqualTo(manager);
            assertThat(t.task().escalatedFromId()).isNull();
            assertThat(t.task().dueDate()).isEqualTo(FRIDAY.plusDays(3));
        }

        @Test
        void superiorGivesItBackWithMoreTime() {
            Task escalated = task(TaskStatus.ESCALATED, manager, null, holder, FRIDAY);

            TaskTransition t = rules.apply(escalated, new TaskCommand.ExtendDue(manager, FRIDAY.plusDays(7)), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.ACCEPTED);
            assertThat(t.task().assigneeId()).isEqualTo(holder);
            assertThat(t.task().escalatedFromId()).isNull();
            assertThat(t.task().dueDate()).isEqualTo(FRIDAY.plusDays(7));
            assertThat(t.targetId()).isEqualTo(holder);
            assertThat(t.eventType()).isEqualTo(TaskEventType.DUE_EXTENDED);
        }

        @Test
        void moreTimeMustBeLaterThanTheCurrentDate() {
            Task escalated = task(TaskStatus.ESCALATED, manager, null, holder, FRIDAY);

            refused(escalated, new TaskCommand.ExtendDue(manager, FRIDAY), Code.DUE_DATE_NOT_LATER);
            refused(escalated, new TaskCommand.ExtendDue(manager, FRIDAY.minusDays(2)), Code.DUE_DATE_NOT_LATER);
            assertThat(rules.apply(escalated, new TaskCommand.ExtendDue(manager, FRIDAY.plusDays(1)), TODAY)
                    .task().dueDate()).isEqualTo(FRIDAY.plusDays(1));
        }

        @Test
        void aTaskHandedUpBeforeAnyDateWasGivenCanBeReturnedWithOne() {
            Task escalated = task(TaskStatus.ESCALATED, manager, null, holder, null);

            TaskTransition t = rules.apply(escalated, new TaskCommand.ExtendDue(manager, TODAY), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.ACCEPTED);
            assertThat(t.task().assigneeId()).isEqualTo(holder);
            assertThat(t.task().dueDate()).isEqualTo(TODAY);
        }

        @Test
        void superiorGivesItToSomebodyElse() {
            Task escalated = task(TaskStatus.ESCALATED, manager, null, holder, FRIDAY);

            TaskTransition t = rules.apply(escalated, new TaskCommand.Reassign(manager, stranger), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.ASSIGNED);
            assertThat(t.task().assigneeId()).isEqualTo(stranger);
            assertThat(t.task().escalatedFromId()).isNull();
            assertThat(t.task().dueDate()).as("the new holder gives their own date").isNull();
        }

        @Test
        void thePersonWhoHandedItUpNoLongerDecides() {
            Task escalated = task(TaskStatus.ESCALATED, manager, null, holder, FRIDAY);

            refused(escalated, new TaskCommand.TakeOver(holder, FRIDAY), Code.NOT_ALLOWED);
            refused(escalated, new TaskCommand.ExtendDue(holder, FRIDAY), Code.NOT_ALLOWED);
            refused(escalated, new TaskCommand.Reassign(holder, stranger), Code.NOT_ALLOWED);
        }

        @Test
        void takeOverAndExtendOnlyApplyToEscalatedTasks() {
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.TakeOver(holder, FRIDAY), Code.WRONG_STATUS);
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.ExtendDue(holder, FRIDAY), Code.WRONG_STATUS);
        }
    }

    @Nested
    class ReassignAndCancel {

        @Test
        void assignerGivesADeclinedTaskToSomebodyElse() {
            TaskTransition t = rules.apply(task(TaskStatus.REJECTED), new TaskCommand.Reassign(assigner, stranger), TODAY);

            assertThat(t.task().status()).isEqualTo(TaskStatus.ASSIGNED);
            assertThat(t.task().assigneeId()).isEqualTo(stranger);
            assertThat(t.targetId()).isEqualTo(stranger);
        }

        @Test
        void reassigningToTheCurrentHolderIsRefused() {
            refused(task(TaskStatus.REJECTED), new TaskCommand.Reassign(assigner, holder), Code.TARGET_SAME_PERSON);
        }

        @Test
        void reassigningWithoutATargetIsRefused() {
            refused(task(TaskStatus.REJECTED), new TaskCommand.Reassign(assigner, null), Code.TARGET_REQUIRED);
        }

        @Test
        void aTaskUnderReviewCannotBeReassigned() {
            refused(task(TaskStatus.DONE_REPORTED), new TaskCommand.Reassign(assigner, stranger), Code.WRONG_STATUS);
        }

        @Test
        void theHolderCannotPassTheirTaskSideways() {
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.Reassign(holder, stranger), Code.NOT_ALLOWED);
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.Reassign(stranger, manager), Code.NOT_ALLOWED);
        }

        @Test
        void assignerCancelsWithAReason() {
            TaskTransition t = rules.apply(task(TaskStatus.ACCEPTED),
                    new TaskCommand.Cancel(assigner, ReasonCode.NO_LONGER_NEEDED), TODAY);
            assertThat(t.task().status()).isEqualTo(TaskStatus.CANCELLED);
        }

        @Test
        void onlyTheAssignerCancels() {
            refused(task(TaskStatus.ACCEPTED), new TaskCommand.Cancel(holder, ReasonCode.NO_LONGER_NEEDED),
                    Code.NOT_ALLOWED);
        }
    }

    @ParameterizedTest
    @EnumSource(value = TaskStatus.class, names = {"CLOSED", "CANCELLED"})
    void nothingMovesAFinishedTask(TaskStatus finalStatus) {
        Task done = task(finalStatus, holder, approver, null, FRIDAY);

        refused(done, new TaskCommand.Accept(holder, FRIDAY), Code.WRONG_STATUS);
        refused(done, new TaskCommand.ReportDone(holder, 1), Code.WRONG_STATUS);
        refused(done, new TaskCommand.Reassign(assigner, stranger), Code.WRONG_STATUS);
        refused(done, new TaskCommand.Escalate(holder, ReasonCode.NO_TIME, manager), Code.WRONG_STATUS);
        refused(done, new TaskCommand.Cancel(assigner, ReasonCode.DUPLICATE), Code.WRONG_STATUS);
        refused(done, new TaskCommand.ApproveClosure(approver), Code.WRONG_STATUS);
    }

    @Test
    void versionIsNotTouchedByTheRules() {
        TaskTransition t = rules.apply(task(TaskStatus.ASSIGNED), new TaskCommand.Accept(holder, FRIDAY), TODAY);
        assertThat(t.task().version()).as("storage owns the version counter").isEqualTo(3);
    }
}
