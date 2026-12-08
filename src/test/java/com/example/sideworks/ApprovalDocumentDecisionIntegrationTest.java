package com.example.sideworks;

import com.example.sideworks.approval.dto.ApprovalDecisionRequest;
import com.example.sideworks.approval.dto.ApprovalDraftRequest;
import com.example.sideworks.approval.dto.ApprovalSubmitRequest;
import com.example.sideworks.approval.dto.ApprovalTerminateRequest;
import com.example.sideworks.approval.entity.ApprovalDocumentType;
import com.example.sideworks.approval.repository.ApprovalDocumentTypeRepository;
import com.example.sideworks.approval.service.ApprovalService;
import com.example.sideworks.attendance.service.AttendanceCorrectionService;
import com.example.sideworks.common.exception.BusinessException;
import com.example.sideworks.common.exception.ErrorCode;
import com.example.sideworks.leave.dto.LeaveCancellationDocumentInput;
import com.example.sideworks.leave.dto.LeaveRequestDocumentInput;
import com.example.sideworks.leave.entity.AnnualLeaveBalance;
import com.example.sideworks.leave.entity.LeavePeriod;
import com.example.sideworks.leave.repository.AnnualLeaveBalanceRepository;
import com.example.sideworks.leave.service.LeaveCancellationService;
import com.example.sideworks.leave.service.LeaveRequestService;
import com.example.sideworks.support.MySqlTestcontainersConfig;
import com.example.sideworks.support.RecordingStatementInspector;
import com.example.sideworks.user.entity.User;
import com.example.sideworks.user.entity.UserRole;
import com.example.sideworks.user.entity.UserStatus;
import com.example.sideworks.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 결재 처리(승인·반려·회수·강제 종료)가 문서 종류별 업무 데이터에 주는 결과를 실제 MySQL에서 고정한다.
 * 상신 공통화와 문서 종류별 결과 처리 리팩터링 전후로 같은 결과가 나와야 한다.
 * <ul>
 *     <li>일반 문서: 휴가·근태 업무 테이블을 바꾸지 않는다.</li>
 *     <li>휴가 신청: 최종 승인에서만 연차를 차감하고, 차감 검증이 실패하면 결재 상태도 함께 롤백된다.</li>
 *     <li>휴가 취소: 최종 승인에서만 복원하고, 반려·회수되면 진행 중 표시(pending)를 해제한다.</li>
 *     <li>근태 정정: 승인하면 근태를 바꾸고, 반려·회수·강제 종료되면 진행 중 표시를 해제한다.</li>
 * </ul>
 */
@ActiveProfiles("test")
@Import(MySqlTestcontainersConfig.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.cors.allowed-origins=http://localhost:5173",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "com.example.sideworks.support.RecordingStatementInspector"
})
@Timeout(60)
class ApprovalDocumentDecisionIntegrationTest {

    /** 다른 문서 종류의 결재 처리에서 읽거나 쓰면 안 되는 문서 종류별 업무 테이블. */
    static final List<String> LEAVE_AND_ATTENDANCE_TABLES = List.of(
            "leave_requesttbl", "leave_request_daytbl", "leave_cancellationtbl", "annual_leave_balancetbl",
            "annual_leave_historytbl", "attendance_correctiontbl", "attendancetbl", "attendance_change_historytbl");

    private static final AtomicInteger sequence = new AtomicInteger();

    @Autowired TransactionTemplate transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired AnnualLeaveBalanceRepository balances;
    @Autowired ApprovalDocumentTypeRepository documentTypes;
    @Autowired ApprovalService approvalService;
    @Autowired LeaveRequestService leaveRequestService;
    @Autowired LeaveCancellationService leaveCancellationService;
    @Autowired AttendanceCorrectionService attendanceCorrectionService;
    @Autowired Clock clock;

    private LocalDate leaveDate;
    private LocalDate correctionDate;

    @BeforeEach
    void setUp() {
        LocalDate today = LocalDate.now(clock);
        leaveDate = today.plusWeeks(2).with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        correctionDate = today.minusDays(1);
        while (correctionDate.getDayOfWeek().getValue() > 5) correctionDate = correctionDate.minusDays(1);
        transactions.executeWithoutResult(ignored -> ensureFixture(today));
    }

    // ---------------------------------------------------------------- 일반 문서

    @Test
    void generalDocumentApprovalsCompleteTheDocument() {
        String writer = login("general-writer");
        String first = login("general-first");
        String last = login("general-last");
        createUsers(writer, first, last);
        Long approvalId = submitGeneral(writer, List.of(first, last));

        List<String> intermediate = recordStatements(() -> approvalService.approveApproval(approvalId, first, null));
        assertThat(status(approvalId)).isEqualTo("IN_PROGRESS");
        List<String> finalStep = recordStatements(() -> approvalService.approveApproval(approvalId, last, null));

        assertThat(status(approvalId)).isEqualTo("APPROVED");
        assertThat(historyActions(approvalId)).containsExactly("SUBMITTED", "APPROVED", "APPROVED");
        assertGeneralDecisionStatements(intermediate);
        assertGeneralDecisionStatements(finalStep);
    }

    @Test
    void generalDocumentRejectionAndWithdrawalCloseTheDocument() {
        String writer = login("general-writer");
        String approver = login("general-approver");
        createUsers(writer, approver);
        Long rejected = submitGeneral(writer, List.of(approver));
        Long withdrawn = submitGeneral(writer, List.of(approver));

        List<String> rejection = recordStatements(() -> approvalService.rejectApproval(rejected, approver, decision("보완 필요")));
        List<String> withdrawal = recordStatements(() -> approvalService.cancelApproval(withdrawn, writer));

        assertThat(status(rejected)).isEqualTo("REJECTED");
        assertThat(status(withdrawn)).isEqualTo("CANCELED");
        assertGeneralDecisionStatements(rejection);
        assertGeneralDecisionStatements(withdrawal);
    }

    @Test
    void generalDocumentTerminationClosesTheDocument() {
        String writer = login("general-writer");
        String approver = login("general-approver");
        String admin = login("general-admin");
        createUsers(writer, approver);
        transactions.executeWithoutResult(ignored -> createUser(admin, UserRole.SUPER_ADMIN));
        Long approvalId = submitGeneral(writer, List.of(approver));
        jdbc.update("update usertbl set status = 'INACTIVE' where login_id = ?", approver);

        List<String> termination = recordStatements(() ->
                approvalService.terminateApproval(approvalId, admin, new ApprovalTerminateRequest("퇴사자 결재선 정리")));

        assertThat(status(approvalId)).isEqualTo("TERMINATED");
        assertGeneralDecisionStatements(termination);
    }

    // ---------------------------------------------------------------- 휴가 신청

    @Test
    void leaveRequestUsesBalanceOnlyAtFinalApproval() {
        String owner = login("leave-owner");
        String first = login("leave-first");
        String last = login("leave-last");
        createLeaveOwner(owner, "2.0");
        createUsers(first, last);
        Long approvalId = leaveRequestService.submit(owner, leaveInput(List.of(first, last)), List.of());

        approvalService.approveApproval(approvalId, first, null);
        assertThat(remainingDays(owner)).isEqualByComparingTo("2.0");
        assertThat(leaveHistoryActions(owner)).isEmpty();

        approvalService.approveApproval(approvalId, last, null);
        assertThat(status(approvalId)).isEqualTo("APPROVED");
        assertThat(remainingDays(owner)).isEqualByComparingTo("1.0");
        assertThat(leaveHistoryActions(owner)).containsExactly("USE");
    }

    @Test
    void leaveRequestRejectionKeepsBalance() {
        String owner = login("leave-owner");
        String approver = login("leave-approver");
        createLeaveOwner(owner, "2.0");
        createUsers(approver);
        Long approvalId = leaveRequestService.submit(owner, leaveInput(List.of(approver)), List.of());

        approvalService.rejectApproval(approvalId, approver, decision("일정 조정"));

        assertThat(status(approvalId)).isEqualTo("REJECTED");
        assertThat(remainingDays(owner)).isEqualByComparingTo("2.0");
        assertThat(leaveHistoryActions(owner)).isEmpty();
    }

    @Test
    void leaveFinalApprovalFailureRollsBackTheDecision() {
        String owner = login("leave-owner");
        String approver = login("leave-approver");
        createLeaveOwner(owner, "2.0");
        createUsers(approver);
        Long approvalId = leaveRequestService.submit(owner, leaveInput(List.of(approver)), List.of());
        // 최종 승인 시점에 휴가 시작일이 이미 지났다면 차감 검증이 실패해야 한다.
        jdbc.update("""
                update leave_request_daytbl d join leave_requesttbl r on r.leave_request_id = d.leave_request_id
                set d.leave_date = ? where r.approval_id = ?
                """, LocalDate.now(clock).minusDays(1), approvalId);

        Throwable failure = catchThrowable(() -> approvalService.approveApproval(approvalId, approver, null));

        assertThat(failure).isInstanceOfSatisfying(BusinessException.class, error ->
                assertThat(error.getErrorCode()).isEqualTo(ErrorCode.LEAVE_INVALID_DATE));
        assertThat(status(approvalId)).isEqualTo("IN_PROGRESS");
        assertThat(lineStatuses(approvalId)).containsExactly("PENDING");
        assertThat(historyActions(approvalId)).containsExactly("SUBMITTED");
        assertThat(remainingDays(owner)).isEqualByComparingTo("2.0");
        assertThat(leaveHistoryActions(owner)).isEmpty();
    }

    // ---------------------------------------------------------------- 휴가 취소

    @Test
    void leaveCancellationRestoresOnlyAtFinalApproval() {
        String owner = login("cancel-owner");
        String first = login("cancel-first");
        String last = login("cancel-last");
        createLeaveOwner(owner, "2.0");
        createUsers(first, last);
        Long leaveRequestId = approvedLeaveRequestId(owner, first);
        Long approvalId = leaveCancellationService.submit(owner, new LeaveCancellationDocumentInput(
                leaveRequestId, "일정 변경", null, List.of(userId(first), userId(last)), null, null, null), List.of());

        approvalService.approveApproval(approvalId, first, null);
        assertThat(remainingDays(owner)).isEqualByComparingTo("1.0");
        assertThat(pendingCancellation(approvalId)).isEqualTo(leaveRequestId);

        approvalService.approveApproval(approvalId, last, null);
        assertThat(status(approvalId)).isEqualTo("APPROVED");
        assertThat(remainingDays(owner)).isEqualByComparingTo("2.0");
        assertThat(leaveHistoryActions(owner)).containsExactly("USE", "RESTORE");
        assertThat(pendingCancellation(approvalId)).isNull();
        assertThat(jdbc.queryForObject("select canceled_at is not null from leave_requesttbl where leave_request_id = ?",
                Boolean.class, leaveRequestId)).isTrue();
    }

    @Test
    void leaveCancellationRejectionAndWithdrawalReleasePendingCancellation() {
        String owner = login("cancel-owner");
        String approver = login("cancel-approver");
        createLeaveOwner(owner, "2.0");
        createUsers(approver);
        Long leaveRequestId = approvedLeaveRequestId(owner, approver);
        var input = new LeaveCancellationDocumentInput(leaveRequestId, "일정 변경", userId(approver));

        Long rejected = leaveCancellationService.submit(owner, input, List.of());
        approvalService.rejectApproval(rejected, approver, decision("취소 불가"));
        assertThat(pendingCancellation(rejected)).isNull();

        Long withdrawn = leaveCancellationService.submit(owner, input, List.of());
        approvalService.cancelApproval(withdrawn, owner);
        assertThat(status(withdrawn)).isEqualTo("CANCELED");
        assertThat(pendingCancellation(withdrawn)).isNull();

        // 진행 중 표시가 풀렸으므로 같은 휴가를 다시 취소 신청할 수 있다.
        Long again = leaveCancellationService.submit(owner, input, List.of());
        assertThat(pendingCancellation(again)).isEqualTo(leaveRequestId);
        assertThat(remainingDays(owner)).isEqualByComparingTo("1.0");
        assertThat(leaveHistoryActions(owner)).containsExactly("USE");
    }

    // ---------------------------------------------------------------- 근태 정정

    @Test
    void attendanceCorrectionApprovalAppliesTheCorrection() {
        String writer = login("correction-writer");
        String hr = login("correction-hr");
        createUsers(writer);
        transactions.executeWithoutResult(ignored -> createUser(hr, UserRole.HR_MANAGER));
        Long approvalId = submitCorrection(writer, hr);

        approvalService.approveApproval(approvalId, hr, null);

        assertThat(status(approvalId)).isEqualTo("APPROVED");
        assertThat(pendingCorrection(approvalId)).isNull();
        assertThat(jdbc.queryForObject("""
                select count(*) from attendancetbl a join usertbl u on u.user_id = a.user_id
                where u.login_id = ? and a.attendance_date = ? and a.check_out_at is not null
                """, Integer.class, writer, correctionDate)).isOne();
        assertThat(jdbc.queryForObject("select count(*) from attendance_change_historytbl where approval_id = ?",
                Integer.class, approvalId)).isOne();
    }

    @Test
    void attendanceCorrectionRejectionWithdrawalAndTerminationReleasePendingCorrection() {
        String writer = login("correction-writer");
        String hr = login("correction-hr");
        String admin = login("correction-admin");
        createUsers(writer);
        transactions.executeWithoutResult(ignored -> {
            createUser(hr, UserRole.HR_MANAGER);
            createUser(admin, UserRole.SUPER_ADMIN);
        });

        Long rejected = submitCorrection(writer, hr);
        approvalService.rejectApproval(rejected, hr, decision("증빙 부족"));
        assertThat(pendingCorrection(rejected)).isNull();

        Long withdrawn = submitCorrection(writer, hr);
        approvalService.cancelApproval(withdrawn, writer);
        assertThat(pendingCorrection(withdrawn)).isNull();

        Long terminated = submitCorrection(writer, hr);
        jdbc.update("update usertbl set status = 'INACTIVE' where login_id = ?", hr);
        approvalService.terminateApproval(terminated, admin, new ApprovalTerminateRequest("결재자 퇴사"));
        assertThat(status(terminated)).isEqualTo("TERMINATED");
        assertThat(pendingCorrection(terminated)).isNull();

        assertThat(jdbc.queryForObject("""
                select count(*) from attendancetbl a join usertbl u on u.user_id = a.user_id where u.login_id = ?
                """, Integer.class, writer)).isZero();
    }

    // ---------------------------------------------------------------- 검증 도구

    /** 일반 문서의 결재 처리는 휴가·근태 업무 테이블을 읽거나 쓰지 않는다. */
    void assertGeneralDecisionStatements(List<String> statements) {
        assertThat(statements).as("결재 처리 SQL을 기록했어야 한다").isNotEmpty();
        assertThat(touchedTables(statements, LEAVE_AND_ATTENDANCE_TABLES))
                .as("일반 문서 처리에서 실행한 SQL: %s", statements).isEmpty();
    }

    static List<String> touchedTables(List<String> statements, List<String> tables) {
        List<String> touched = new ArrayList<>();
        for (String table : tables) {
            if (statements.stream().anyMatch(sql -> sql.toLowerCase(Locale.ROOT).matches("(?s).*\\b" + table + "\\b.*"))) {
                touched.add(table);
            }
        }
        return touched;
    }

    private static List<String> recordStatements(Runnable action) {
        RecordingStatementInspector.start();
        try {
            action.run();
            return RecordingStatementInspector.stop();
        } finally {
            RecordingStatementInspector.stop();
        }
    }

    private Long submitGeneral(String writer, List<String> approvers) {
        Long typeId = jdbc.queryForObject(
                "select approval_document_type_id from approval_document_typetbl where type_code = 'DECISION_GENERAL'", Long.class);
        ApprovalDraftRequest draft = new ApprovalDraftRequest();
        ReflectionTestUtils.setField(draft, "documentTypeId", typeId);
        ReflectionTestUtils.setField(draft, "title", "결재 처리 기준선");
        ReflectionTestUtils.setField(draft, "content", "본문");
        Long approvalId = approvalService.createDraft(writer, draft);
        ApprovalSubmitRequest submit = new ApprovalSubmitRequest();
        ReflectionTestUtils.setField(submit, "approverIds", approvers.stream().map(this::userId).toList());
        approvalService.submitApproval(approvalId, writer, submit);
        return approvalId;
    }

    private Long submitCorrection(String writer, String hr) {
        var input = new AttendanceCorrectionService.Input(correctionDate, correctionDate.atTime(9, 0),
                correctionDate.atTime(18, 0), "출근 기록 누락", userId(hr), null, null);
        return attendanceCorrectionService.submitDocument(writer,
                new AttendanceCorrectionService.DocumentInput("[근태 정정] " + correctionDate, input), List.of());
    }

    private Long approvedLeaveRequestId(String owner, String approver) {
        Long approvalId = leaveRequestService.submit(owner, leaveInput(List.of(approver)), List.of());
        approvalService.approveApproval(approvalId, approver, null);
        return jdbc.queryForObject("select leave_request_id from leave_requesttbl where approval_id = ?",
                Long.class, approvalId);
    }

    private LeaveRequestDocumentInput leaveInput(List<String> approvers) {
        return new LeaveRequestDocumentInput(leaveDate, leaveDate, LeavePeriod.FULL, "개인 일정", null,
                approvers.stream().map(this::userId).toList(), null, null, null);
    }

    private static ApprovalDecisionRequest decision(String comment) {
        ApprovalDecisionRequest request = new ApprovalDecisionRequest();
        ReflectionTestUtils.setField(request, "comment", comment);
        return request;
    }

    private String status(Long approvalId) {
        return jdbc.queryForObject("select approval_status from approvaltbl where approval_id = ?", String.class, approvalId);
    }

    private List<String> lineStatuses(Long approvalId) {
        return jdbc.queryForList("select approval_status from approval_linetbl where approval_id = ? order by approval_step",
                String.class, approvalId);
    }

    private List<String> historyActions(Long approvalId) {
        return jdbc.queryForList(
                "select action_type from approval_historytbl where approval_id = ? order by approval_history_id",
                String.class, approvalId);
    }

    private BigDecimal remainingDays(String owner) {
        return jdbc.queryForObject("""
                select b.remaining_days from annual_leave_balancetbl b join usertbl u on u.user_id = b.user_id
                where u.login_id = ? and b.leave_year = ?
                """, BigDecimal.class, owner, leaveDate.getYear());
    }

    private List<String> leaveHistoryActions(String owner) {
        return jdbc.queryForList("""
                select h.action_type from annual_leave_historytbl h
                join annual_leave_balancetbl b on b.annual_leave_balance_id = h.balance_id
                join usertbl u on u.user_id = b.user_id
                where u.login_id = ? and h.action_type <> 'GRANT' order by h.annual_leave_history_id
                """, String.class, owner);
    }

    private Long pendingCancellation(Long approvalId) {
        return jdbc.queryForObject("select pending_leave_request_id from leave_cancellationtbl where approval_id = ?",
                Long.class, approvalId);
    }

    private LocalDate pendingCorrection(Long approvalId) {
        return jdbc.queryForObject("select pending_date from attendance_correctiontbl where approval_id = ?",
                LocalDate.class, approvalId);
    }

    private Long userId(String login) {
        return jdbc.queryForObject("select user_id from usertbl where login_id = ?", Long.class, login);
    }

    private static String login(String prefix) {
        return prefix + "-" + sequence.incrementAndGet();
    }

    private void createUsers(String... logins) {
        transactions.executeWithoutResult(ignored -> {
            for (String login : logins) createUser(login, UserRole.USER);
        });
    }

    private void createLeaveOwner(String owner, String days) {
        transactions.executeWithoutResult(ignored -> balances.save(
                AnnualLeaveBalance.grant(createUser(owner, UserRole.USER), leaveDate.getYear(), new BigDecimal(days))));
    }

    private User createUser(String loginId, UserRole role) {
        return users.save(User.create(loginId, "test-only", loginId, null, null,
                loginId, null, LocalDate.of(2025, 1, 1), null, null, role, UserStatus.ACTIVE));
    }

    private void ensureFixture(LocalDate today) {
        if (jdbc.queryForObject("select count(*) from approval_document_typetbl where type_code = 'DECISION_GENERAL'",
                Integer.class) > 0) return;
        documentTypes.save(ApprovalDocumentType.createGeneral("DECISION_GENERAL", "결재 처리 기준선", null, null, 1));
        for (String type : List.of("LEAVE_REQUEST", "LEAVE_CANCELLATION", "ATTENDANCE_CORRECTION")) {
            if (jdbc.queryForObject("select count(*) from approval_document_typetbl where type_code = ?",
                    Integer.class, type) > 0) continue;
            jdbc.update("""
                    insert into approval_document_typetbl
                    (type_code, type_name, behavior_type, is_system, active, sort_order, version, created_at, updated_at)
                    values (?, ?, ?, 1, 1, 1, 0, now(), now())
                    """, type, type, type);
        }
        // 같은 테스트 컨텍스트를 쓰는 다른 클래스가 이미 넣었으면 정책을 하나만 유지한다(적용 정책이 둘이면 충돌 오류).
        if (jdbc.queryForObject("select count(*) from work_policytbl where status = 'ACTIVE'", Integer.class) > 0) return;
        jdbc.update("""
                insert into work_policytbl
                (policy_name, work_start_time, work_end_time, break_start_time, break_end_time,
                 late_grace_minutes, effective_from, status, created_at, updated_at)
                values ('결재 처리 기준선', '09:00:00', '18:00:00', '12:00:00', '13:00:00', 0, ?, 'ACTIVE', now(), now())
                """, today.minusDays(30));
        Long policyId = jdbc.queryForObject(
                "select work_policy_id from work_policytbl where policy_name = '결재 처리 기준선'", Long.class);
        for (DayOfWeek day : DayOfWeek.values()) {
            jdbc.update("""
                    insert into work_policy_daytbl (work_policy_id, day_of_week, is_working, created_at, updated_at)
                    values (?, ?, ?, now(), now())
                    """, policyId, day.name(), day.getValue() <= 5);
        }
    }
}
