package com.example.sideworks;

import com.example.sideworks.approval.dto.ApprovalDraftRequest;
import com.example.sideworks.approval.dto.ApprovalSubmitRequest;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 네 가지 상신 경로(일반 결재, 휴가 신청, 휴가 취소, 근태 정정)가 공통으로 남기는 결과와
 * 경로별 오류 코드를 실제 MySQL에서 고정한다. 공통 상신 저장을 추출해도 같은 결과가 나와야 한다.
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
class ApprovalSubmissionIntegrationTest {

    private static final long MISSING_USER_ID = 9_999_999L;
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

    @Test
    void generalSubmissionSavesLinesCcsHistoryAndNotifications() {
        String writer = login("writer");
        String first = login("first");
        String last = login("last");
        String cc = login("cc");
        createUsers(writer, first, last, cc);

        Long approvalId = submitGeneral(writer, List.of(userId(first), userId(last)), List.of(userId(cc)));

        assertSubmitted(approvalId, writer, List.of(first, last), List.of(cc));
    }

    @Test
    void leaveRequestSubmissionSavesLinesCcsHistoryAndNotifications() {
        String owner = login("owner");
        String first = login("first");
        String last = login("last");
        String cc = login("cc");
        createLeaveOwner(owner);
        createUsers(first, last, cc);

        Long approvalId = leaveRequestService.submit(owner,
                leaveInput(List.of(userId(first), userId(last)), List.of(userId(cc))), List.of());

        assertSubmitted(approvalId, owner, List.of(first, last), List.of(cc));
        assertThat(count("select count(*) from leave_requesttbl where approval_id = ?", approvalId)).isOne();
    }

    @Test
    void leaveCancellationSubmissionSavesLinesCcsHistoryAndNotifications() {
        String owner = login("owner");
        String approver = login("approver");
        String cc = login("cc");
        createLeaveOwner(owner);
        createUsers(approver, cc);
        Long leaveRequestId = approvedLeaveRequestId(owner, approver);

        Long approvalId = leaveCancellationService.submit(owner, new LeaveCancellationDocumentInput(
                leaveRequestId, "일정 변경", null, List.of(userId(approver)), List.of(userId(cc)), null, null), List.of());

        assertSubmitted(approvalId, owner, List.of(approver), List.of(cc));
        assertThat(count("select count(*) from leave_cancellationtbl where approval_id = ?", approvalId)).isOne();
    }

    @Test
    void attendanceCorrectionSubmissionSavesSingleLineHistoryAndNotification() {
        String writer = login("writer");
        String hr = login("hr");
        createUsers(writer);
        transactions.executeWithoutResult(ignored -> createUser(hr, UserRole.HR_MANAGER));

        Long approvalId = submitCorrection(writer, userId(hr));

        assertSubmitted(approvalId, writer, List.of(hr), List.of());
        assertThat(count("select count(*) from attendance_correctiontbl where approval_id = ?", approvalId)).isOne();
    }

    @Test
    void generalSubmissionReportsMissingParticipantAsUserNotFound() {
        String writer = login("writer");
        String approver = login("approver");
        createUsers(writer, approver);

        assertError(() -> submitGeneral(writer, List.of(MISSING_USER_ID), List.of()), ErrorCode.USER_NOT_FOUND);
        assertError(() -> submitGeneral(writer, List.of(userId(approver)), List.of(MISSING_USER_ID)),
                ErrorCode.USER_NOT_FOUND);
        assertThat(count("""
                select count(*) from approvaltbl a join usertbl u on u.user_id = a.writer_id
                where u.login_id = ? and a.approval_status <> 'DRAFT'
                """, writer)).isZero();
    }

    @Test
    void leaveSubmissionsReportMissingParticipantsAsInvalidApproverOrCc() {
        String owner = login("owner");
        String approver = login("approver");
        createLeaveOwner(owner);
        createUsers(approver);

        assertError(() -> leaveRequestService.submit(owner,
                leaveInput(List.of(MISSING_USER_ID), List.of()), List.of()), ErrorCode.INVALID_APPROVER);
        assertError(() -> leaveRequestService.submit(owner,
                leaveInput(List.of(userId(approver)), List.of(MISSING_USER_ID)), List.of()), ErrorCode.INVALID_CC_USER);

        Long leaveRequestId = approvedLeaveRequestId(owner, approver);
        assertError(() -> leaveCancellationService.submit(owner, new LeaveCancellationDocumentInput(
                leaveRequestId, "일정 변경", null, List.of(MISSING_USER_ID), null, null, null), List.of()),
                ErrorCode.INVALID_APPROVER);
        assertError(() -> leaveCancellationService.submit(owner, new LeaveCancellationDocumentInput(
                leaveRequestId, "일정 변경", null, List.of(userId(approver)), List.of(MISSING_USER_ID), null, null),
                List.of()), ErrorCode.INVALID_CC_USER);
        assertThat(count("select count(*) from leave_cancellationtbl c join leave_requesttbl r "
                + "on r.leave_request_id = c.leave_request_id where r.leave_request_id = ?", leaveRequestId)).isZero();
    }

    @Test
    void participantsMustBeActiveAndDifferentFromWriter() {
        String writer = login("writer");
        String inactive = login("inactive");
        createUsers(writer, inactive);
        jdbc.update("update usertbl set status = 'INACTIVE' where login_id = ?", inactive);

        assertError(() -> submitGeneral(writer, List.of(userId(writer)), List.of()), ErrorCode.INVALID_APPROVER);
        assertError(() -> submitGeneral(writer, List.of(userId(inactive)), List.of()), ErrorCode.INVALID_APPROVER);

        String owner = login("owner");
        String approver = login("approver");
        createLeaveOwner(owner);
        createUsers(approver);
        assertError(() -> leaveRequestService.submit(owner,
                leaveInput(List.of(userId(approver)), List.of(userId(owner))), List.of()), ErrorCode.INVALID_CC_USER);
        assertError(() -> leaveRequestService.submit(owner,
                leaveInput(List.of(userId(approver)), List.of(userId(inactive))), List.of()), ErrorCode.INVALID_CC_USER);
    }

    @Test
    void attendanceCorrectionRequiresActiveHrApprover() {
        String writer = login("writer");
        String plain = login("plain");
        createUsers(writer, plain);

        assertError(() -> submitCorrection(writer, userId(plain)), ErrorCode.INVALID_APPROVER);
        assertError(() -> submitCorrection(writer, MISSING_USER_ID), ErrorCode.INVALID_APPROVER);
    }

    // ---------------------------------------------------------------- 검증 도구

    private void assertSubmitted(Long approvalId, String writer, List<String> approvers, List<String> ccs) {
        Map<String, Object> approval = jdbc.queryForMap(
                "select approval_status, current_step, submitted_at from approvaltbl where approval_id = ?", approvalId);
        assertThat(approval.get("approval_status")).isEqualTo("IN_PROGRESS");
        assertThat(((Number) approval.get("current_step")).intValue()).isOne();
        assertThat(approval.get("submitted_at")).isNotNull();

        List<Map<String, Object>> lines = jdbc.queryForList("""
                select u.login_id, l.approval_step, l.approval_status from approval_linetbl l
                join usertbl u on u.user_id = l.approver_id where l.approval_id = ? order by l.approval_step
                """, approvalId);
        assertThat(lines).extracting(row -> row.get("login_id")).containsExactlyElementsOf(approvers);
        assertThat(lines).extracting(row -> ((Number) row.get("approval_step")).intValue())
                .containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(1, approvers.size()).boxed().toList());
        assertThat(lines).extracting(row -> row.get("approval_status")).containsExactlyElementsOf(
                java.util.stream.IntStream.range(0, approvers.size()).mapToObj(i -> i == 0 ? "PENDING" : "WAITING").toList());

        assertThat(jdbc.queryForList("""
                select u.login_id from approval_cctbl c join usertbl u on u.user_id = c.user_id
                where c.approval_id = ? order by c.approval_cc_id
                """, String.class, approvalId)).containsExactlyElementsOf(ccs);

        List<Map<String, Object>> histories = jdbc.queryForList("""
                select u.login_id, h.action_step, h.action_type from approval_historytbl h
                join usertbl u on u.user_id = h.actor_id where h.approval_id = ?
                """, approvalId);
        assertThat(histories).hasSize(1);
        assertThat(histories.getFirst().get("login_id")).isEqualTo(writer);
        assertThat(((Number) histories.getFirst().get("action_step")).intValue()).isZero();
        assertThat(histories.getFirst().get("action_type")).isEqualTo("SUBMITTED");

        List<String> expectedRecipients = new java.util.ArrayList<>();
        expectedRecipients.add(approvers.getFirst() + ":APPROVAL_REQUEST");
        ccs.forEach(cc -> expectedRecipients.add(cc + ":APPROVAL_REFERENCE"));
        assertThat(jdbc.queryForList("""
                select concat(u.login_id, ':', n.notification_type) from notificationtbl n
                join usertbl u on u.user_id = n.recipient_id where n.approval_id = ? order by n.notification_id
                """, String.class, approvalId)).containsExactlyInAnyOrderElementsOf(expectedRecipients);
    }

    private static void assertError(Runnable action, ErrorCode expected) {
        Throwable failure = catchThrowable(action::run);
        assertThat(failure).isInstanceOfSatisfying(BusinessException.class, error ->
                assertThat(error.getErrorCode()).isEqualTo(expected));
    }

    private Long submitGeneral(String writer, List<Long> approverIds, List<Long> ccUserIds) {
        Long typeId = jdbc.queryForObject(
                "select approval_document_type_id from approval_document_typetbl where type_code = 'SUBMISSION_GENERAL'",
                Long.class);
        ApprovalDraftRequest draft = new ApprovalDraftRequest();
        ReflectionTestUtils.setField(draft, "documentTypeId", typeId);
        ReflectionTestUtils.setField(draft, "title", "상신 기준선");
        ReflectionTestUtils.setField(draft, "content", "본문");
        Long approvalId = approvalService.createDraft(writer, draft);
        ApprovalSubmitRequest submit = new ApprovalSubmitRequest();
        ReflectionTestUtils.setField(submit, "approverIds", approverIds);
        ReflectionTestUtils.setField(submit, "ccUserIds", ccUserIds);
        approvalService.submitApproval(approvalId, writer, submit);
        return approvalId;
    }

    private Long submitCorrection(String writer, Long approverId) {
        var input = new AttendanceCorrectionService.Input(correctionDate, correctionDate.atTime(9, 0),
                correctionDate.atTime(18, 0), "출근 기록 누락", approverId, null, null);
        return attendanceCorrectionService.submitDocument(writer,
                new AttendanceCorrectionService.DocumentInput("[근태 정정] " + correctionDate, input), List.of());
    }

    private Long approvedLeaveRequestId(String owner, String approver) {
        Long approvalId = leaveRequestService.submit(owner, leaveInput(List.of(userId(approver)), List.of()), List.of());
        approvalService.approveApproval(approvalId, approver, null);
        return jdbc.queryForObject("select leave_request_id from leave_requesttbl where approval_id = ?",
                Long.class, approvalId);
    }

    private LeaveRequestDocumentInput leaveInput(List<Long> approverIds, List<Long> ccUserIds) {
        return new LeaveRequestDocumentInput(leaveDate, leaveDate, LeavePeriod.FULL, "개인 일정", null,
                approverIds, ccUserIds, null, null);
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private Long userId(String login) {
        return jdbc.queryForObject("select user_id from usertbl where login_id = ?", Long.class, login);
    }

    private static String login(String prefix) {
        return "submission-" + prefix + "-" + sequence.incrementAndGet();
    }

    private void createUsers(String... logins) {
        transactions.executeWithoutResult(ignored -> {
            for (String login : logins) createUser(login, UserRole.USER);
        });
    }

    private void createLeaveOwner(String owner) {
        transactions.executeWithoutResult(ignored -> balances.save(
                AnnualLeaveBalance.grant(createUser(owner, UserRole.USER), leaveDate.getYear(), new BigDecimal("5.0"))));
    }

    private User createUser(String loginId, UserRole role) {
        return users.save(User.create(loginId, "test-only", loginId, null, null,
                loginId, null, LocalDate.of(2025, 1, 1), null, null, role, UserStatus.ACTIVE));
    }

    private void ensureFixture(LocalDate today) {
        if (count("select count(*) from approval_document_typetbl where type_code = 'SUBMISSION_GENERAL'") > 0) return;
        documentTypes.save(ApprovalDocumentType.createGeneral("SUBMISSION_GENERAL", "상신 기준선", null, null, 1));
        for (String type : List.of("LEAVE_REQUEST", "LEAVE_CANCELLATION", "ATTENDANCE_CORRECTION")) {
            if (count("select count(*) from approval_document_typetbl where type_code = ?", type) > 0) continue;
            jdbc.update("""
                    insert into approval_document_typetbl
                    (type_code, type_name, behavior_type, is_system, active, sort_order, version, created_at, updated_at)
                    values (?, ?, ?, 1, 1, 1, 0, now(), now())
                    """, type, type, type);
        }
        // 같은 테스트 컨텍스트를 쓰는 다른 클래스가 이미 넣었으면 정책을 하나만 유지한다(적용 정책이 둘이면 충돌 오류).
        if (count("select count(*) from work_policytbl where status = 'ACTIVE'") > 0) return;
        jdbc.update("""
                insert into work_policytbl
                (policy_name, work_start_time, work_end_time, break_start_time, break_end_time,
                 late_grace_minutes, effective_from, status, created_at, updated_at)
                values ('상신 기준선', '09:00:00', '18:00:00', '12:00:00', '13:00:00', 0, ?, 'ACTIVE', now(), now())
                """, today.minusDays(30));
        Long policyId = jdbc.queryForObject(
                "select work_policy_id from work_policytbl where policy_name = '상신 기준선'", Long.class);
        for (DayOfWeek day : DayOfWeek.values()) {
            jdbc.update("""
                    insert into work_policy_daytbl (work_policy_id, day_of_week, is_working, created_at, updated_at)
                    values (?, ?, ?, now(), now())
                    """, policyId, day.name(), day.getValue() <= 5);
        }
    }
}
