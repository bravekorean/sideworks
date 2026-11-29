package com.example.sideworks;

import com.example.sideworks.approval.dto.ApprovalDecisionRequest;
import com.example.sideworks.approval.dto.ApprovalTerminateRequest;
import com.example.sideworks.approval.entity.Approval;
import com.example.sideworks.approval.entity.ApprovalDelegation;
import com.example.sideworks.approval.entity.ApprovalDocumentType;
import com.example.sideworks.approval.entity.ApprovalLine;
import com.example.sideworks.approval.entity.ApprovalLineStatus;
import com.example.sideworks.approval.entity.ApprovalStatus;
import com.example.sideworks.approval.repository.ApprovalDelegationRepository;
import com.example.sideworks.approval.repository.ApprovalDocumentTypeRepository;
import com.example.sideworks.approval.repository.ApprovalLineRepository;
import com.example.sideworks.approval.repository.ApprovalRepository;
import com.example.sideworks.approval.service.ApprovalService;
import com.example.sideworks.leave.dto.LeaveCancellationDocumentInput;
import com.example.sideworks.leave.dto.LeaveRequestDocumentInput;
import com.example.sideworks.leave.entity.AnnualLeaveBalance;
import com.example.sideworks.leave.entity.AnnualLeaveHistory;
import com.example.sideworks.leave.entity.LeavePeriod;
import com.example.sideworks.leave.repository.AnnualLeaveBalanceRepository;
import com.example.sideworks.leave.repository.AnnualLeaveHistoryRepository;
import com.example.sideworks.leave.service.LeaveCancellationService;
import com.example.sideworks.leave.service.LeaveRequestService;
import com.example.sideworks.common.exception.BusinessException;
import com.example.sideworks.common.exception.ErrorCode;
import com.example.sideworks.notification.service.ApprovalNotificationWorkflow;
import com.example.sideworks.support.MySqlTestcontainersConfig;
import com.example.sideworks.user.entity.User;
import com.example.sideworks.user.entity.UserRole;
import com.example.sideworks.user.entity.UserStatus;
import com.example.sideworks.user.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;

@ActiveProfiles("test")
@Import(MySqlTestcontainersConfig.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.cors.allowed-origins=http://localhost:5173",
        "spring.datasource.hikari.connection-init-sql=SET SESSION innodb_lock_wait_timeout=2"
})
@Timeout(30)
class LockContentionIntegrationTest {

    @Autowired TransactionTemplate transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired UserRepository users;
    @Autowired ApprovalDocumentTypeRepository documentTypes;
    @Autowired ApprovalRepository approvals;
    @Autowired ApprovalLineRepository lines;
    @Autowired ApprovalService approvalService;
    @Autowired AnnualLeaveBalanceRepository balances;
    @Autowired AnnualLeaveHistoryRepository leaveHistories;
    @Autowired ApprovalDelegationRepository delegations;
    @Autowired LeaveRequestService leaveRequestService;
    @Autowired LeaveCancellationService leaveCancellationService;
    @Autowired Clock clock;
    @MockitoSpyBean ApprovalNotificationWorkflow notificationWorkflow;

    @Autowired MySQLContainer<?> mysql;

    // 커밋·롤백 검증에만 더 긴 대기 한도를 사용한다. 시간 초과 검증은 기본 2초 설정을 사용한다.
    private static final Duration LOCK_WAIT_POLL_LIMIT = Duration.ofSeconds(5);

    @Test
    void waitingApprovalSeesNotInProgressAfterLeaderCommits() throws Exception {
        Long approvalId = transactions.execute(ignored -> createSubmittedApproval(
                createUser("commit-writer"), createUser("commit-approver"), createGeneralType("COMMIT_GENERAL")));
        holdLeaderInsideApproval(false);

        FollowerResult follower = leaderThenFollower("approvaltbl",
                () -> approve(approvalId, "commit-approver"),
                () -> approve(approvalId, "commit-approver"));

        assertThat(follower.leaderFailure()).isNull();
        assertThat(follower.failure()).isInstanceOfSatisfying(BusinessException.class, error ->
                assertThat(error.getErrorCode()).isEqualTo(ErrorCode.APPROVAL_NOT_IN_PROGRESS));
        assertFollowerWaitedForLeader(follower);
        assertThat(approvals.findById(approvalId).orElseThrow().getApprovalStatus()).isEqualTo(ApprovalStatus.APPROVED);
        assertThat(count("select count(*) from approval_historytbl where approval_id = ? and action_type = 'APPROVED'",
                approvalId)).isEqualTo(1);
        assertThat(count("select count(*) from notificationtbl where approval_id = ? and event_key = 'FINAL_APPROVED'",
                approvalId)).isEqualTo(1);
    }

    @Test
    void waitingNextStepApproverSeesLineActivatedByLeader() throws Exception {
        Long approvalId = transactions.execute(ignored -> createTwoStepApproval(
                createUser("snapshot-writer"), createUser("snapshot-first"), createUser("snapshot-second"),
                createGeneralType("SNAPSHOT_GENERAL")));
        holdLeaderInsideApproval(false);

        // 후속 요청은 선행이 1단계를 커밋하기 전에 시작해 문서 잠금을 기다린다.
        FollowerResult follower = leaderThenFollower("approvaltbl",
                () -> approve(approvalId, "snapshot-first"),
                () -> approve(approvalId, "snapshot-second"));

        assertThat(follower.leaderFailure()).isNull();
        assertFollowerWaitedForLeader(follower);
        // 잠금을 얻은 시점에는 2단계가 PENDING이므로 승인돼야 한다.
        assertThat(follower.failure()).isNull();
        assertThat(approvals.findById(approvalId).orElseThrow().getApprovalStatus()).isEqualTo(ApprovalStatus.APPROVED);
        assertThat(count("select count(*) from approval_historytbl where approval_id = ? and action_type = 'APPROVED'",
                approvalId)).isEqualTo(2);
    }

    @Test
    void waitingNextStepApproverCanRejectLineActivatedByLeader() throws Exception {
        Long approvalId = transactions.execute(ignored -> createTwoStepApproval(
                createUser("reject-race-writer"), createUser("reject-race-first"), createUser("reject-race-second"),
                createGeneralType("REJECT_RACE_GENERAL")));
        holdLeaderInsideApproval(false);

        var reason = new ApprovalDecisionRequest();
        ReflectionTestUtils.setField(reason, "comment", "보완 필요");
        FollowerResult follower = leaderThenFollower("approvaltbl",
                () -> approve(approvalId, "reject-race-first"),
                () -> approvalService.rejectApproval(approvalId, "reject-race-second", reason));

        assertThat(follower.leaderFailure()).isNull();
        assertFollowerWaitedForLeader(follower);
        assertThat(follower.failure()).isNull();
        assertThat(approvals.findById(approvalId).orElseThrow().getApprovalStatus()).isEqualTo(ApprovalStatus.REJECTED);
        assertThat(count("select count(*) from approval_historytbl where approval_id = ? and action_type = 'REJECTED'",
                approvalId)).isEqualTo(1);
    }

    @Test
    void waitingTerminationSeesLineActivatedByLeader() throws Exception {
        Long approvalId = transactions.execute(ignored -> {
            createUser("terminate-race-admin", UserRole.SUPER_ADMIN, UserStatus.ACTIVE);
            return createTwoStepApproval(createUser("terminate-race-writer"), createUser("terminate-race-first"),
                    createUser("terminate-race-second", UserRole.USER, UserStatus.INACTIVE),
                    createGeneralType("TERMINATE_RACE_GENERAL"));
        });
        holdLeaderInsideApproval(false);

        // 2단계 결재자가 비활성이므로, 1단계 승인이 커밋된 뒤의 상태로 판단하면 종료할 수 있어야 한다.
        FollowerResult follower = leaderThenFollower("approvaltbl",
                () -> approve(approvalId, "terminate-race-first"),
                () -> approvalService.terminateApproval(approvalId, "terminate-race-admin",
                        new ApprovalTerminateRequest("비활성 결재자")));

        assertThat(follower.leaderFailure()).isNull();
        assertFollowerWaitedForLeader(follower);
        assertThat(follower.failure()).isNull();
        assertThat(approvals.findById(approvalId).orElseThrow().getApprovalStatus())
                .isEqualTo(ApprovalStatus.TERMINATED);
    }

    @Test
    void forbiddenTerminationDoesNotWaitForDocumentLock() throws Exception {
        Long approvalId = transactions.execute(ignored -> createSubmittedApproval(
                createUser("terminate-lock-writer"), createUser("terminate-lock-approver"),
                createGeneralType("TERMINATE_LOCK_GENERAL")));

        whileHoldingLock(
                () -> approvals.findByIdForUpdate(approvalId).orElseThrow(),
                () -> {
                    // 잠금을 기다렸다면 대기 한도 초과(1205)로 끝난다. whileHoldingLock은 이 판정이 끝날 때까지
                    // 잠금 보유 트랜잭션이 살아 있는지 확인하므로, 잠금이 걸린 동안 권한 오류로 끝났음을 보장한다.
                    // 시간 단언은 CI 스케줄링에 흔들리므로 두지 않는다. 잠금 호출이 없는지는 단위 테스트가 확인한다.
                    Throwable failure = catchThrowable(() -> approvalService.terminateApproval(
                            approvalId, "terminate-lock-writer", new ApprovalTerminateRequest("사유")));
                    assertThat(failure).isInstanceOfSatisfying(BusinessException.class, error ->
                            assertThat(error.getErrorCode()).isEqualTo(ErrorCode.APPROVAL_TERMINATE_FORBIDDEN));
                });
    }

    @Test
    void waitingWriterCannotCancelAfterLeaderApprovesFirstStep() throws Exception {
        Long approvalId = transactions.execute(ignored -> createTwoStepApproval(
                createUser("cancel-race-writer"), createUser("cancel-race-first"), createUser("cancel-race-second"),
                createGeneralType("CANCEL_RACE_GENERAL")));
        holdLeaderInsideApproval(false);

        FollowerResult follower = leaderThenFollower("approvaltbl",
                () -> approve(approvalId, "cancel-race-first"),
                () -> approvalService.cancelApproval(approvalId, "cancel-race-writer"));

        assertThat(follower.leaderFailure()).isNull();
        assertFollowerWaitedForLeader(follower);
        // 잠금을 얻은 시점에는 1단계가 이미 처리됐으므로 회수할 수 없어야 한다.
        assertThat(follower.failure()).isInstanceOfSatisfying(BusinessException.class, error ->
                assertThat(error.getErrorCode()).isEqualTo(ErrorCode.APPROVAL_CANCEL_NOT_ALLOWED));
        Approval approval = approvals.findById(approvalId).orElseThrow();
        assertThat(approval.getApprovalStatus()).isEqualTo(ApprovalStatus.IN_PROGRESS);
        assertThat(approval.getCurrentStep()).isEqualTo(2);
        assertThat(count("select count(*) from approval_historytbl where approval_id = ? and action_type = 'CANCELED'",
                approvalId)).isZero();
    }

    @Test
    void waitingApprovalSucceedsAfterLeaderRollsBack() throws Exception {
        Long approvalId = transactions.execute(ignored -> createSubmittedApproval(
                createUser("rollback-writer"), createUser("rollback-approver"), createGeneralType("ROLLBACK_GENERAL")));
        holdLeaderInsideApproval(true);

        FollowerResult follower = leaderThenFollower("approvaltbl",
                () -> approve(approvalId, "rollback-approver"),
                () -> approve(approvalId, "rollback-approver"));

        assertThat(follower.leaderFailure()).isInstanceOf(LeaderRollback.class);
        assertThat(follower.failure()).isNull();
        assertFollowerWaitedForLeader(follower);
        assertThat(approvals.findById(approvalId).orElseThrow().getApprovalStatus()).isEqualTo(ApprovalStatus.APPROVED);
        assertThat(count("select count(*) from approval_historytbl where approval_id = ? and action_type = 'APPROVED'",
                approvalId)).isEqualTo(1);
        assertThat(count("select count(*) from notificationtbl where approval_id = ?", approvalId)).isEqualTo(1);
    }

    @Test
    void waitingLeaveRequestIsRejectedAfterLeaderReservesLastDay() throws Exception {
        LeaveFixture fixture = createLeaveFixture("commit-leave-owner", "commit-leave-approver");
        holdLeaderInsideLeaveSubmission(false);

        FollowerResult follower = leaderThenFollower("usertbl",
                () -> leaveRequestService.submit("commit-leave-owner", fixture.input(), List.of()),
                () -> leaveRequestService.submit("commit-leave-owner", fixture.input(), List.of()));

        assertThat(follower.leaderFailure()).isNull();
        assertThat(follower.failure()).isInstanceOfSatisfying(BusinessException.class, error ->
                assertThat(error.getErrorCode()).isEqualTo(ErrorCode.LEAVE_INSUFFICIENT_BALANCE));
        assertFollowerWaitedForLeader(follower);
        assertThat(count("select count(*) from leave_requesttbl lr join approvaltbl a on a.approval_id = lr.approval_id "
                + "where a.writer_id = ?", fixture.ownerId())).isEqualTo(1);
        assertThat(balances.findByUser_UserIdAndLeaveYear(fixture.ownerId(), fixture.leaveDate().getYear())
                .orElseThrow().getRemainingDays()).isEqualByComparingTo("1.0");
    }

    @Test
    void waitingLeaveRequestSucceedsAfterLeaderRollsBack() throws Exception {
        LeaveFixture fixture = createLeaveFixture("rollback-leave-owner", "rollback-leave-approver");
        holdLeaderInsideLeaveSubmission(true);

        FollowerResult follower = leaderThenFollower("usertbl",
                () -> leaveRequestService.submit("rollback-leave-owner", fixture.input(), List.of()),
                () -> leaveRequestService.submit("rollback-leave-owner", fixture.input(), List.of()));

        assertThat(follower.leaderFailure()).isInstanceOf(LeaderRollback.class);
        assertThat(follower.failure()).isNull();
        assertFollowerWaitedForLeader(follower);
        assertThat(count("select count(*) from approvaltbl where writer_id = ?", fixture.ownerId())).isEqualTo(1);
        assertThat(count("select count(*) from leave_requesttbl lr join approvaltbl a on a.approval_id = lr.approval_id "
                + "where a.writer_id = ?", fixture.ownerId())).isEqualTo(1);
    }

    @Test
    void sameOwnerLeaveDocumentsFinalApprovedConcurrentlyKeepBalanceAndHistoryConsistent() throws Exception {
        LocalDate firstDay = mondayWithTuesdayInSameYear();
        LocalDate secondDay = firstDay.plusDays(1);
        Long ownerId = transactions.execute(ignored -> {
            User owner = createUser("final-race-owner");
            createUser("final-race-first-approver");
            createUser("final-race-second-approver");
            AnnualLeaveBalance balance = balances.save(
                    AnnualLeaveBalance.grant(owner, firstDay.getYear(), new BigDecimal("2.0")));
            leaveHistories.save(AnnualLeaveHistory.grant(balance));
            insertLeavePolicy();
            return owner.getUserId();
        });
        Long firstApprovalId = leaveRequestService.submit("final-race-owner", new LeaveRequestDocumentInput(
                firstDay, firstDay, LeavePeriod.FULL, "동시 최종 승인 1", userId("final-race-first-approver")),
                List.of());
        Long secondApprovalId = leaveRequestService.submit("final-race-owner", new LeaveRequestDocumentInput(
                secondDay, secondDay, LeavePeriod.FULL, "동시 최종 승인 2", userId("final-race-second-approver")),
                List.of());
        holdLeaderInsideApproval(false);

        // 서로 다른 문서이므로 문서 잠금은 겹치지 않는다. 후속 요청은 같은 직원의 사용자 행 잠금을 기다려야 한다.
        FollowerResult follower = leaderThenFollower("usertbl",
                () -> approve(firstApprovalId, "final-race-first-approver"),
                () -> approve(secondApprovalId, "final-race-second-approver"));

        assertThat(follower.leaderFailure()).isNull();
        assertFollowerWaitedForLeader(follower);
        // 잔액 2.0일에서 1.0일씩 두 건을 쓰므로 둘 다 승인돼야 한다.
        assertThat(follower.failure()).isNull();
        for (Long approvalId : List.of(firstApprovalId, secondApprovalId)) {
            assertThat(approvals.findById(approvalId).orElseThrow().getApprovalStatus())
                    .isEqualTo(ApprovalStatus.APPROVED);
        }
        AnnualLeaveBalance balance = balances.findByUser_UserIdAndLeaveYear(ownerId, firstDay.getYear()).orElseThrow();
        assertThat(balance.getRemainingDays()).isEqualByComparingTo("0.0");

        // 이력은 선행 → 후속 순서로 1.0, 0.0을 남기고, 부여량과 증감의 합이 현재 잔액과 같아야 한다.
        List<Map<String, Object>> uses = jdbc.queryForList("""
                select h.leave_request_id, h.days_delta, h.balance_after
                from annual_leave_historytbl h
                where h.balance_id = ? and h.action_type = 'USE'
                order by h.annual_leave_history_id
                """, balance.getAnnualLeaveBalanceId());
        assertThat(uses).hasSize(2);
        assertThat(uses).extracting(row -> row.get("leave_request_id")).containsExactly(
                leaveRequestId(firstApprovalId), leaveRequestId(secondApprovalId));
        assertThat(uses).extracting(row -> (BigDecimal) row.get("days_delta"))
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("-1.0"), new BigDecimal("-1.0"));
        assertThat(uses).extracting(row -> (BigDecimal) row.get("balance_after"))
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("1.0"), new BigDecimal("0.0"));
        assertThat(jdbc.queryForObject(
                "select sum(days_delta) from annual_leave_historytbl where balance_id = ?",
                BigDecimal.class, balance.getAnnualLeaveBalanceId())).isEqualByComparingTo(balance.getRemainingDays());
    }

    @Test
    void cancellationFinalApprovalFirstThenLeaveFinalApprovalKeepsBalanceAndHistoryConsistent() throws Exception {
        UseAndRestoreFixture fixture = createUseAndRestoreFixture("restore-first");
        holdLeaderInsideApproval(false);

        // 서로 다른 문서이므로 후속 요청은 같은 직원의 작성자 행 잠금을 기다려야 한다.
        FollowerResult follower = leaderThenFollower("usertbl",
                () -> approve(fixture.cancellationApprovalId(), "restore-first-cancel-approver"),
                () -> approve(fixture.newLeaveApprovalId(), "restore-first-leave-approver"));

        assertThat(follower.leaderFailure()).isNull();
        assertFollowerWaitedForLeader(follower);
        assertThat(follower.failure()).isNull();
        // 1.0 → 복원 2.0 → 차감 1.0
        assertUseAndRestoreResult(fixture, List.of("GRANT", "USE", "RESTORE", "USE"),
                List.of("2.0", "1.0", "2.0", "1.0"));
    }

    @Test
    void leaveFinalApprovalFirstThenCancellationFinalApprovalKeepsBalanceAndHistoryConsistent() throws Exception {
        UseAndRestoreFixture fixture = createUseAndRestoreFixture("use-first");
        holdLeaderInsideApproval(false);

        FollowerResult follower = leaderThenFollower("usertbl",
                () -> approve(fixture.newLeaveApprovalId(), "use-first-leave-approver"),
                () -> approve(fixture.cancellationApprovalId(), "use-first-cancel-approver"));

        assertThat(follower.leaderFailure()).isNull();
        assertFollowerWaitedForLeader(follower);
        assertThat(follower.failure()).isNull();
        // 1.0 → 차감 0.0 → 복원 1.0
        assertUseAndRestoreResult(fixture, List.of("GRANT", "USE", "USE", "RESTORE"),
                List.of("2.0", "1.0", "0.0", "1.0"));
    }

    @Test
    void forbiddenLeaveApprovalDoesNotWaitForWriterLock() throws Exception {
        LeaveFixture fixture = createLeaveFixture("forbidden-leave-owner", "forbidden-leave-approver");
        transactions.executeWithoutResult(ignored -> createUser("forbidden-leave-outsider"));
        Long approvalId = leaveRequestService.submit("forbidden-leave-owner", fixture.input(), List.of());

        // 같은 직원의 다른 휴가 처리가 작성자 행을 쥔 상황이다.
        whileHoldingLock(
                () -> users.lockLeaveOwner("forbidden-leave-owner").orElseThrow(),
                () -> {
                    // 결재선과 무관한 사용자는 작성자 잠금을 기다리지 않고 권한 오류로 끝나야 한다.
                    // 잠금을 기다렸다면 대기 한도 초과(1205)로 끝난다. 시간 단언은 두지 않는다.
                    Throwable forbidden = catchThrowable(() -> approve(approvalId, "forbidden-leave-outsider"));
                    assertThat(forbidden).isInstanceOfSatisfying(BusinessException.class, error ->
                            assertThat(error.getErrorCode()).isEqualTo(ErrorCode.APPROVAL_DECISION_FORBIDDEN));
                    // 실제 결재자는 잔액을 최신 값으로 읽기 위해 작성자 잠금을 기다린다.
                    assertLockTimeout("leave approver waits for writer",
                            () -> approve(approvalId, "forbidden-leave-approver"));
                });

        assertThat(approvals.findById(approvalId).orElseThrow().getApprovalStatus())
                .isEqualTo(ApprovalStatus.IN_PROGRESS);
        assertThat(count("select count(*) from approval_historytbl where approval_id = ? and action_type = 'APPROVED'",
                approvalId)).isZero();
    }

    @Test
    void forbiddenLeaveApprovalDoesNotWaitForDelegationLock() throws Exception {
        LeaveFixture fixture = createLeaveFixture("delegation-lock-owner", "delegation-lock-approver");
        LocalDate today = LocalDate.now(clock);
        Long approverId = transactions.execute(ignored -> {
            User approver = users.findByLoginId("delegation-lock-approver").orElseThrow();
            User delegatee = createUser("delegation-lock-delegatee");
            createUser("delegation-lock-outsider");
            delegations.save(ApprovalDelegation.create(approver, delegatee, today, today.plusDays(30), approver));
            return approver.getUserId();
        });
        Long approvalId = leaveRequestService.submit("delegation-lock-owner", fixture.input(), List.of());

        // 위임 수정·취소 트랜잭션이 결재자의 위임 행을 쥔 상황이다.
        whileHoldingLock(
                () -> assertThat(delegations.findOverlappingForUpdate(approverId, today, today)).hasSize(1),
                () -> {
                    // 사전 검사는 위임을 잠금 없이 읽으므로 결재선과 무관한 사용자는 바로 권한 오류로 끝나야 한다.
                    Throwable forbidden = catchThrowable(() -> approve(approvalId, "delegation-lock-outsider"));
                    assertThat(forbidden).isInstanceOfSatisfying(BusinessException.class, error ->
                            assertThat(error.getErrorCode()).isEqualTo(ErrorCode.APPROVAL_DECISION_FORBIDDEN));
                    // 대결자는 사전 검사를 통과하고, 잠금 뒤 위임의 최신 상태를 확인하려고 위임 잠금을 기다린다.
                    assertLockTimeout("delegatee waits for delegation",
                            () -> approve(approvalId, "delegation-lock-delegatee"));
                });

        assertThat(approvals.findById(approvalId).orElseThrow().getApprovalStatus())
                .isEqualTo(ApprovalStatus.IN_PROGRESS);
        assertThat(count("select count(*) from approval_historytbl where approval_id = ? and action_type = 'APPROVED'",
                approvalId)).isZero();
    }

    @Test
    void sameApprovalTimesOutWithoutChangingDecisionState() throws Exception {
        Long approvalId = transactions.execute(ignored -> {
            User writer = createUser("contended-writer");
            User approver = createUser("contended-approver");
            return createSubmittedApproval(writer, approver, createGeneralType("CONTENDED_GENERAL"));
        });

        assertThat(jdbc.queryForObject("select @@session.innodb_lock_wait_timeout", Integer.class)).isEqualTo(2);
        whileHoldingLock(
                () -> approvals.findByIdForUpdate(approvalId).orElseThrow(),
                () -> assertLockTimeout("same approval", () -> approve(approvalId, "contended-approver")));

        assertThat(approvals.findById(approvalId).orElseThrow().getApprovalStatus())
                .isEqualTo(ApprovalStatus.IN_PROGRESS);
        assertThat(jdbc.queryForObject("select approval_status from approval_linetbl where approval_id = ?",
                String.class, approvalId)).isEqualTo("PENDING");
        assertThat(count("select count(*) from approval_historytbl where approval_id = ?", approvalId)).isZero();
        assertThat(count("select count(*) from notificationtbl where approval_id = ?", approvalId)).isZero();
    }

    @Test
    void differentApprovalCommitsWhileFirstDocumentRemainsLocked() throws Exception {
        List<Long> ids = transactions.execute(ignored -> {
            User writer = createUser("independent-writer");
            User approver = createUser("independent-approver");
            ApprovalDocumentType type = createGeneralType("INDEPENDENT_GENERAL");
            return List.of(createSubmittedApproval(writer, approver, type),
                    createSubmittedApproval(writer, approver, type));
        });
        Long lockedId = ids.getFirst();
        Long independentId = ids.getLast();

        whileHoldingLock(
                () -> approvals.findByIdForUpdate(lockedId).orElseThrow(),
                () -> {
                    approve(independentId, "independent-approver");
                    assertThat(approvals.findById(independentId).orElseThrow().getApprovalStatus())
                            .isEqualTo(ApprovalStatus.APPROVED);
                });

        assertThat(approvals.findById(lockedId).orElseThrow().getApprovalStatus())
                .isEqualTo(ApprovalStatus.IN_PROGRESS);
        assertThat(count("select count(*) from approval_historytbl where approval_id = ?", independentId)).isEqualTo(1);
        assertThat(count("select count(*) from notificationtbl where approval_id = ?", independentId)).isEqualTo(1);
    }

    @Test
    void positiveJpaLockTimeoutHintDoesNotOverrideMysqlSessionTimeout() throws Exception {
        Long approvalId = transactions.execute(ignored -> {
            User writer = createUser("hint-writer");
            User approver = createUser("hint-approver");
            return createSubmittedApproval(writer, approver, createGeneralType("LOCK_HINT_GENERAL"));
        });

        // 잠금만 조회해 1초 JPA 힌트와 2초 DB 설정의 효과를 분리한다.
        whileHoldingLock(
                () -> approvals.findByIdForUpdate(approvalId).orElseThrow(),
                () -> {
                    long start = System.nanoTime();
                    Throwable failure = catchThrowable(() -> transactions.executeWithoutResult(ignored ->
                            entityManager.createQuery("select a from Approval a where a.approvalId = :id", Approval.class)
                                    .setParameter("id", approvalId)
                                    .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                                    .setHint("jakarta.persistence.lock.timeout", 1_000)
                                    .getSingleResult()));
                    assertMysqlWaitTimeout("1-second JPA hint", failure, start);
                });
    }

    @Test
    void sameLeaveOwnerTimesOutButDifferentOwnerCanSubmit() throws Exception {
        LocalDate leaveDate = LocalDate.now(clock).plusWeeks(2)
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        var leaveUsers = transactions.execute(ignored -> {
            User locked = createUser("locked-leave-owner");
            User independent = createUser("independent-leave-owner");
            User approver = createUser("lock-test-leave-approver");
            for (User owner : List.of(locked, independent)) {
                balances.save(AnnualLeaveBalance.grant(owner, leaveDate.getYear(), new BigDecimal("1.0")));
            }
            insertLeavePolicy();
            return new LeaveUsers(locked.getUserId(), independent.getUserId(), approver.getUserId());
        });
        var input = new LeaveRequestDocumentInput(
                leaveDate, leaveDate, LeavePeriod.FULL, "잠금 대기 검증", leaveUsers.approverId());

        whileHoldingLock(
                () -> users.lockLeaveOwner("locked-leave-owner").orElseThrow(),
                () -> {
                    assertLockTimeout("same leave owner",
                            () -> leaveRequestService.submit("locked-leave-owner", input, List.of()));
                    Long approvalId = leaveRequestService.submit("independent-leave-owner", input, List.of());
                    assertThat(count("select count(*) from approvaltbl where approval_id = ? and writer_id = ?",
                            approvalId, leaveUsers.independentId())).isEqualTo(1);
                    assertThat(count("select count(*) from leave_requesttbl where approval_id = ?", approvalId))
                            .isEqualTo(1);
                });

        assertThat(count("select count(*) from approvaltbl where writer_id = ?", leaveUsers.lockedId())).isZero();
        for (Long ownerId : List.of(leaveUsers.lockedId(), leaveUsers.independentId())) {
            assertThat(balances.findByUser_UserIdAndLeaveYear(ownerId, leaveDate.getYear())
                    .orElseThrow().getRemainingDays()).isEqualByComparingTo("1.0");
        }
    }

    private static final ThreadLocal<Boolean> LEADER = ThreadLocal.withInitial(() -> false);
    private volatile CountDownLatch leaderReached;
    private volatile CountDownLatch leaderRelease;
    private volatile long leaderConnectionId;

    /** 승인 경로에서 문서 잠금을 얻은 뒤, 커밋 직전(알림 기록)에 선행 스레드만 멈춘다. */
    private void holdLeaderInsideApproval(boolean rollback) {
        doAnswer(invocation -> {
            holdIfLeader(rollback);
            return invocation.callRealMethod();
        }).when(spiedWorkflow()).onApproved(any(), anyInt());
    }

    /** 휴가 신청 경로에서 사용자 잠금을 얻은 뒤, 커밋 직전(상신 알림)에 선행 스레드만 멈춘다. */
    private void holdLeaderInsideLeaveSubmission(boolean rollback) {
        doAnswer(invocation -> {
            holdIfLeader(rollback);
            return invocation.callRealMethod();
        }).when(spiedWorkflow()).onSubmitted(any(), any(), any());
    }

    /** 트랜잭션 프록시를 거치지 않고 안쪽 Mockito spy에 직접 스텁한다(MANDATORY 전파 검사 회피). */
    private ApprovalNotificationWorkflow spiedWorkflow() {
        return AopTestUtils.getUltimateTargetObject(notificationWorkflow);
    }

    private void holdIfLeader(boolean rollback) {
        if (!LEADER.get()) return;
        // JpaTransactionManager가 같은 커넥션을 JdbcTemplate에도 묶어 주므로 선행 트랜잭션의 연결 ID가 나온다.
        leaderConnectionId = jdbc.queryForObject("select connection_id()", Long.class);
        leaderReached.countDown();
        await(leaderRelease, 20);
        if (rollback) throw new LeaderRollback();
    }

    /**
     * 선행 요청이 잠금을 쥔 지점에 도달한 뒤 후속 요청을 보낸다.
     * MySQL이 "후속이 선행 연결에 막혀 {@code expectedTable} 행 잠금을 기다린다"고 보고하는 것을 확인한 뒤에야
     * 선행을 풀어 커밋 또는 롤백시킨다. 시간 측정값은 기록용이며 판정에 쓰지 않는다.
     */
    private FollowerResult leaderThenFollower(String expectedTable, Runnable leaderAction, Runnable followerAction)
            throws Exception {
        leaderReached = new CountDownLatch(1);
        leaderRelease = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try (Connection observer = DriverManager.getConnection(mysql.getJdbcUrl(), "root", mysql.getPassword())) {
            Callable<Throwable> leaderTask = () -> {
                LEADER.set(true);
                try {
                    leaderAction.run();
                    return null;
                } catch (Throwable error) {
                    return error;
                } finally {
                    LEADER.remove();
                }
            };
            Future<Throwable> leader = executor.submit(leaderTask);
            await(leaderReached, 10);

            Callable<FollowerOutcome> followerTask = () -> {
                long start = System.nanoTime();
                Throwable failure = catchThrowable(() -> transactions.executeWithoutResult(ignored -> {
                    jdbc.execute("SET SESSION innodb_lock_wait_timeout=10");
                    try {
                        followerAction.run();
                    } finally {
                        jdbc.execute("SET SESSION innodb_lock_wait_timeout=2");
                    }
                }));
                return new FollowerOutcome(failure, Duration.ofNanos(System.nanoTime() - start).toMillis());
            };
            Future<FollowerOutcome> follower = executor.submit(followerTask);

            boolean followerBlocked;
            boolean followerFinishedWhileHeld;
            try {
                followerBlocked = awaitLockWait(observer, expectedTable, leaderConnectionId);
                followerFinishedWhileHeld = follower.isDone();
            } finally {
                leaderRelease.countDown();
            }

            FollowerOutcome outcome = follower.get(10, SECONDS);
            Throwable leaderFailure = leader.get(10, SECONDS);
            System.out.printf("follower on %s: blocked=%s, waited %d ms (leader=%s, follower=%s)%n", expectedTable,
                    followerBlocked, outcome.waitedMs(), describe(leaderFailure), describe(outcome.failure()));
            return new FollowerResult(leaderFailure, outcome.failure(), outcome.waitedMs(),
                    followerBlocked, followerFinishedWhileHeld);
        } finally {
            leaderRelease.countDown();
            executor.shutdownNow();
        }
    }

    /**
     * performance_schema에서 "선행 연결이 쥔 잠금 때문에 다른 트랜잭션이 {@code table}의 행 잠금을 기다리는" 행이
     * 정확히 1개 보일 때까지 폴링한다. 테스트 계정에는 performance_schema 조회 권한이 없어 컨테이너 root로 별도 연결한다.
     */
    private boolean awaitLockWait(Connection observer, String table, long blockingConnectionId) throws Exception {
        String sql = """
                select count(*)
                from performance_schema.data_lock_waits w
                join performance_schema.data_locks requested
                  on requested.engine_lock_id = w.requesting_engine_lock_id
                join performance_schema.threads blocking
                  on blocking.thread_id = w.blocking_thread_id
                join performance_schema.threads requesting
                  on requesting.thread_id = w.requesting_thread_id
                where requested.object_schema = ?
                  and requested.object_name = ?
                  and blocking.processlist_id = ?
                  and requesting.processlist_id <> ?
                """;
        long deadline = System.nanoTime() + LOCK_WAIT_POLL_LIMIT.toNanos();
        try (PreparedStatement statement = observer.prepareStatement(sql)) {
            statement.setString(1, mysql.getDatabaseName());
            statement.setString(2, table);
            statement.setLong(3, blockingConnectionId);
            statement.setLong(4, blockingConnectionId);
            while (System.nanoTime() < deadline) {
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    if (rows.getInt(1) == 1) return true;
                }
                Thread.sleep(50);
            }
        }
        return false;
    }

    private static String describe(Throwable error) {
        if (error == null) return "success";
        if (error instanceof BusinessException business) return business.getErrorCode().name();
        return error.getClass().getSimpleName();
    }

    /** MySQL이 후속 요청의 행 잠금 대기를 보고했고, 그동안 후속 요청이 끝나지 않았는지 확인한다. */
    private static void assertFollowerWaitedForLeader(FollowerResult follower) {
        assertThat(follower.followerBlocked()).as("MySQL이 후속 트랜잭션의 행 잠금 대기를 보고해야 한다").isTrue();
        assertThat(follower.followerFinishedWhileHeld()).as("선행이 잠금을 쥔 동안 후속 요청이 끝나면 안 된다").isFalse();
    }

    private LeaveFixture createLeaveFixture(String ownerLogin, String approverLogin) {
        LocalDate leaveDate = LocalDate.now(clock).plusWeeks(2).with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        return transactions.execute(ignored -> {
            User owner = createUser(ownerLogin);
            User approver = createUser(approverLogin);
            balances.save(AnnualLeaveBalance.grant(owner, leaveDate.getYear(), new BigDecimal("1.0")));
            insertLeavePolicy();
            var input = new LeaveRequestDocumentInput(
                    leaveDate, leaveDate, LeavePeriod.FULL, "커밋 후 재판단 검증", approver.getUserId());
            return new LeaveFixture(owner.getUserId(), leaveDate, input);
        });
    }

    private record FollowerOutcome(Throwable failure, long waitedMs) {}

    private record FollowerResult(Throwable leaderFailure, Throwable failure, long waitedMs,
                                  boolean followerBlocked, boolean followerFinishedWhileHeld) {}

    private record LeaveFixture(Long ownerId, LocalDate leaveDate, LeaveRequestDocumentInput input) {}

    private static final class LeaderRollback extends RuntimeException {
        LeaderRollback() {
            super("선행 트랜잭션 롤백 유도", null, false, false);
        }
    }

    private void whileHoldingLock(Runnable acquire, Runnable contender) throws Exception {
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var holder = executor.submit(() -> transactions.executeWithoutResult(ignored -> {
                acquire.run();
                locked.countDown();
                await(release, 20);
            }));
            try {
                await(locked, 10);
                contender.run();
                assertThat(holder.isDone()).as("잠금 보유 트랜잭션이 아직 종료되지 않아야 한다").isFalse();
            } finally {
                release.countDown();
                holder.get(10, SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch, long seconds) {
        try {
            assertThat(latch.await(seconds, SECONDS)).as("트랜잭션 신호 대기").isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("트랜잭션 신호 대기 중 인터럽트", e);
        }
    }

    private static void assertLockTimeout(String scenario, Runnable action) {
        long start = System.nanoTime();
        Throwable failure = catchThrowable(action::run);
        assertThat(failure).isInstanceOf(PessimisticLockingFailureException.class);
        assertMysqlWaitTimeout(scenario, failure, start);
    }

    private static void assertMysqlWaitTimeout(String scenario, Throwable failure, long start) {
        long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
        assertThat(failure).hasRootCauseInstanceOf(SQLException.class);
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertThat(((SQLException) cause).getErrorCode()).isEqualTo(1205);
        assertThat(elapsedMs).as("%s의 잠금 대기 시간(ms)", scenario).isBetween(1_750L, 8_000L);
        System.out.printf("%s: %s, MySQL error 1205, elapsed=%d ms%n",
                scenario, failure.getClass().getSimpleName(), elapsedMs);
    }

    private void approve(Long approvalId, String approverLogin) {
        approvalService.approveApproval(approvalId, approverLogin, new ApprovalDecisionRequest());
    }

    private User createUser(String loginId) {
        return createUser(loginId, UserRole.USER, UserStatus.ACTIVE);
    }

    private User createUser(String loginId, UserRole role, UserStatus status) {
        return users.save(User.create(loginId, "test-only", loginId, null, null,
                loginId, null, LocalDate.of(2025, 1, 1),
                null, null, role, status));
    }

    private ApprovalDocumentType createGeneralType(String code) {
        return documentTypes.save(ApprovalDocumentType.createGeneral(code, "잠금 경합 검증", null, null, 1));
    }

    private Long createSubmittedApproval(User writer, User approver, ApprovalDocumentType type) {
        Approval approval = approvals.save(Approval.createDraft(writer, "잠금 검증", "본문", type));
        approval.submit(LocalDateTime.now(clock));
        lines.save(ApprovalLine.create(approval, approver, 1, ApprovalLineStatus.PENDING));
        return approval.getApprovalId();
    }

    private Long createTwoStepApproval(User writer, User first, User second, ApprovalDocumentType type) {
        Approval approval = approvals.save(Approval.createDraft(writer, "스냅샷 검증", "본문", type));
        approval.submit(LocalDateTime.now(clock));
        lines.save(ApprovalLine.create(approval, first, 1, ApprovalLineStatus.PENDING));
        lines.save(ApprovalLine.create(approval, second, 2, ApprovalLineStatus.WAITING));
        return approval.getApprovalId();
    }

    private void insertLeavePolicy() {
        // 같은 컨텍스트의 여러 테스트가 공유하므로 문서 종류와 근무정책은 한 번만 만든다.
        // 근무정책 시작일은 오늘로 둔다. 먼저 실행된 테스트의 휴가일에 맞추면 그보다 이른 날짜를 쓰는 테스트가 실패한다.
        if (count("select count(*) from approval_document_typetbl where type_code = 'LEAVE_REQUEST'") > 0) return;
        jdbc.update("""
                insert into approval_document_typetbl
                (type_code, type_name, behavior_type, is_system, active, sort_order, version, created_at, updated_at)
                values ('LEAVE_REQUEST', '휴가 신청', 'LEAVE_REQUEST', 1, 1, 1, 0, now(), now())
                """);
        jdbc.update("""
                insert into work_policytbl
                (policy_name, work_start_time, work_end_time, break_start_time, break_end_time,
                 late_grace_minutes, effective_from, status, created_at, updated_at)
                values ('잠금 경합 검증', '09:00:00', '18:00:00', '12:00:00', '13:00:00',
                        0, ?, 'ACTIVE', now(), now())
                """, LocalDate.now(clock));
        Long policyId = jdbc.queryForObject(
                "select work_policy_id from work_policytbl where policy_name = '잠금 경합 검증'", Long.class);
        for (DayOfWeek day : DayOfWeek.values()) {
            jdbc.update("""
                    insert into work_policy_daytbl
                    (work_policy_id, day_of_week, is_working, created_at, updated_at)
                    values (?, ?, ?, now(), now())
                    """, policyId, day.name(), day.getValue() <= 5);
        }
    }

    /**
     * 잔액 2.0일 직원이 1일 휴가(원 휴가)를 승인받아 잔액 1.0일이 된 뒤, 원 휴가의 취소 문서와
     * 다른 날짜의 1일 휴가 문서를 함께 진행 중으로 둔다. 두 문서의 최종 승인은 각각 잔액 복원과 차감이다.
     */
    private UseAndRestoreFixture createUseAndRestoreFixture(String prefix) {
        String owner = prefix + "-owner";
        LocalDate originalDay = mondayWithTuesdayInSameYear();
        LocalDate newDay = originalDay.plusDays(1);
        Long ownerId = transactions.execute(ignored -> {
            User user = createUser(owner);
            for (String role : List.of("original", "cancel", "leave")) createUser(prefix + "-" + role + "-approver");
            AnnualLeaveBalance balance = balances.save(
                    AnnualLeaveBalance.grant(user, originalDay.getYear(), new BigDecimal("2.0")));
            leaveHistories.save(AnnualLeaveHistory.grant(balance));
            insertLeavePolicy();
            if (count("select count(*) from approval_document_typetbl where type_code = 'LEAVE_CANCELLATION'") == 0) {
                jdbc.update("""
                        insert into approval_document_typetbl
                        (type_code, type_name, behavior_type, is_system, active, sort_order, version, created_at, updated_at)
                        values ('LEAVE_CANCELLATION', '휴가 취소', 'LEAVE_CANCELLATION', 1, 1, 2, 0, now(), now())
                        """);
            }
            return user.getUserId();
        });
        Long originalApprovalId = leaveRequestService.submit(owner, new LeaveRequestDocumentInput(
                originalDay, originalDay, LeavePeriod.FULL, "취소할 휴가", userId(prefix + "-original-approver")),
                List.of());
        approve(originalApprovalId, prefix + "-original-approver");
        Long cancellationApprovalId = leaveCancellationService.submit(owner, new LeaveCancellationDocumentInput(
                leaveRequestId(originalApprovalId), "일정 변경", userId(prefix + "-cancel-approver")), List.of());
        Long newLeaveApprovalId = leaveRequestService.submit(owner, new LeaveRequestDocumentInput(
                newDay, newDay, LeavePeriod.FULL, "새 휴가", userId(prefix + "-leave-approver")), List.of());
        return new UseAndRestoreFixture(ownerId, originalDay.getYear(), originalApprovalId,
                cancellationApprovalId, newLeaveApprovalId);
    }

    private void assertUseAndRestoreResult(UseAndRestoreFixture fixture, List<String> actions, List<String> balancesAfter) {
        for (Long approvalId : List.of(fixture.cancellationApprovalId(), fixture.newLeaveApprovalId())) {
            assertThat(approvals.findById(approvalId).orElseThrow().getApprovalStatus())
                    .isEqualTo(ApprovalStatus.APPROVED);
        }
        assertThat(jdbc.queryForObject("select canceled_at is not null from leave_requesttbl where approval_id = ?",
                Boolean.class, fixture.originalApprovalId())).isTrue();
        AnnualLeaveBalance balance = balances.findByUser_UserIdAndLeaveYear(fixture.ownerId(), fixture.year())
                .orElseThrow();
        assertThat(balance.getRemainingDays()).isEqualByComparingTo("1.0");

        // 이력은 커밋 순서대로 남고, 마지막 이력의 처리 후 잔액과 부여량·증감의 합이 현재 잔액과 같아야 한다.
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select action_type, balance_after from annual_leave_historytbl
                where balance_id = ? order by annual_leave_history_id
                """, balance.getAnnualLeaveBalanceId());
        assertThat(rows).extracting(row -> row.get("action_type")).containsExactlyElementsOf(actions);
        assertThat(rows).extracting(row -> (BigDecimal) row.get("balance_after"))
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactlyElementsOf(balancesAfter.stream().map(BigDecimal::new).toList());
        assertThat(jdbc.queryForObject(
                "select sum(days_delta) from annual_leave_historytbl where balance_id = ?",
                BigDecimal.class, balance.getAnnualLeaveBalanceId())).isEqualByComparingTo(balance.getRemainingDays());
    }

    private record UseAndRestoreFixture(Long ownerId, int year, Long originalApprovalId,
                                        Long cancellationApprovalId, Long newLeaveApprovalId) {}

    /**
     * 2주 뒤 월요일과 그다음 화요일을 같은 해의 연차로 쓰는 날짜를 고른다. 화요일이 다음 해로 넘어가는 연말에는
     * 한 주 뒤 월요일을 쓴다. 두 날짜의 연도가 다르면 잔액 연도가 갈려 테스트가 실행 날짜에 따라 실패한다.
     */
    private LocalDate mondayWithTuesdayInSameYear() {
        LocalDate monday = LocalDate.now(clock).plusWeeks(2).with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        return monday.getYear() == monday.plusDays(1).getYear() ? monday : monday.plusWeeks(1);
    }

    private Long userId(String loginId) {
        return users.findByLoginId(loginId).orElseThrow().getUserId();
    }

    private Long leaveRequestId(Long approvalId) {
        return jdbc.queryForObject("select leave_request_id from leave_requesttbl where approval_id = ?",
                Long.class, approvalId);
    }

    private int count(String sql, Object... ids) {
        return jdbc.queryForObject(sql, Integer.class, ids);
    }

    private record LeaveUsers(Long lockedId, Long independentId, Long approverId) {}
}
