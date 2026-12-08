package com.example.sideworks;

import com.example.sideworks.approval.dto.ApprovalActivityResponse;
import com.example.sideworks.approval.dto.ApprovalListResponse;
import com.example.sideworks.approval.repository.ApprovalRepository;
import com.example.sideworks.support.MySqlTestcontainersConfig;
import com.example.sideworks.support.RecordingStatementInspector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 문서 열람 범위(작성자, 상신 문서의 원 결재자·실제 처리자·참조자)를 쓰는 모든 조회 경로가 같은 문서 집합을 돌려주는지 고정한다.
 * <ul>
 *     <li>통합 검색: QueryDSL 접근 조건(문서 경로 상관)</li>
 *     <li>상세 헤더: QueryDSL 접근 조건(문서 ID 고정)</li>
 *     <li>대시보드 최근 활동: 최신 이력 구간 안의 QueryDSL 접근 조건</li>
 *     <li>최근 활동 목록·건수: 네이티브 UNION(visible CTE)</li>
 * </ul>
 * 깊은 페이지의 최신 구간 SQL은 {@link RecentActivityDeepPageIntegrationTest}가 기준 SQL과 비교한다.
 */
@ActiveProfiles("test")
@Import(MySqlTestcontainersConfig.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.cors.allowed-origins=http://localhost:5173",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "com.example.sideworks.support.RecordingStatementInspector"
})
class ApprovalAccessConditionIntegrationTest {

    private static final String KEYWORD = "열람범위검증";
    private static final long BASE = 880_000L;
    private static final long WRITER = BASE + 1;
    private static final long APPROVER = BASE + 2;
    private static final long DELEGATE = BASE + 3;
    private static final long CC = BASE + 4;
    private static final long OUTSIDER = BASE + 5;

    private static final long DRAFT_WITH_PARTICIPANTS = BASE + 11;
    private static final long IN_PROGRESS = BASE + 12;
    private static final long APPROVED_BY_DELEGATE = BASE + 13;
    private static final long WRITTEN_BY_CC = BASE + 14;
    private static final long OUTSIDER_ONLY = BASE + 15;
    private static final List<Long> DOCUMENTS = List.of(
            DRAFT_WITH_PARTICIPANTS, IN_PROGRESS, APPROVED_BY_DELEGATE, WRITTEN_BY_CC, OUTSIDER_ONLY);

    /** 사용자별로 볼 수 있어야 하는 문서. 임시저장 문서는 작성자만 본다. */
    private static final Map<Long, Set<Long>> EXPECTED = Map.of(
            WRITER, Set.of(DRAFT_WITH_PARTICIPANTS, IN_PROGRESS, APPROVED_BY_DELEGATE, WRITTEN_BY_CC),
            APPROVER, Set.of(IN_PROGRESS, APPROVED_BY_DELEGATE),
            DELEGATE, Set.of(APPROVED_BY_DELEGATE),
            CC, Set.of(APPROVED_BY_DELEGATE, WRITTEN_BY_CC),
            OUTSIDER, Set.of(OUTSIDER_ONLY));

    @Autowired JdbcTemplate jdbc;
    @Autowired ApprovalRepository approvals;
    @Autowired PlatformTransactionManager transactionManager;

    @BeforeEach
    void seed() {
        if (jdbc.queryForObject("select count(*) from usertbl where user_id = ?", Integer.class, WRITER) > 0) return;
        for (long id = WRITER; id <= OUTSIDER; id++) {
            jdbc.update("""
                    insert into usertbl(user_id,login_id,user_pass,user_name,employee_no,user_role,status,created_at,updated_at)
                    values (?,?,'not-a-login-credential',?,?,'USER','ACTIVE','2026-01-01','2026-01-01')
                    """, id, "access-matrix-" + id, "열람자" + (id - BASE), "ACCESS-" + id);
        }
        document(DRAFT_WITH_PARTICIPANTS, WRITER, "DRAFT");
        line(DRAFT_WITH_PARTICIPANTS, APPROVER, null, "WAITING");
        cc(DRAFT_WITH_PARTICIPANTS, CC);

        document(IN_PROGRESS, WRITER, "IN_PROGRESS");
        line(IN_PROGRESS, APPROVER, null, "PENDING");

        document(APPROVED_BY_DELEGATE, WRITER, "APPROVED");
        line(APPROVED_BY_DELEGATE, APPROVER, DELEGATE, "APPROVED");
        cc(APPROVED_BY_DELEGATE, CC);

        document(WRITTEN_BY_CC, CC, "IN_PROGRESS");
        line(WRITTEN_BY_CC, WRITER, null, "PENDING");

        document(OUTSIDER_ONLY, OUTSIDER, "CANCELED");
        line(OUTSIDER_ONLY, APPROVER + 100, null, "PENDING");
    }

    @Test
    void globalSearchReturnsOnlyAccessibleDocuments() {
        EXPECTED.forEach((user, expected) -> {
            List<ApprovalListResponse> found = approvals.searchApprovals(user, false, KEYWORD, PageRequest.of(0, 50))
                    .getContent();
            assertThat(ids(found.stream().map(ApprovalListResponse::getApprovalId).toList()))
                    .as("검색 user=%d", user).isEqualTo(new TreeSet<>(expected));
        });
    }

    @Test
    void detailHeaderIsVisibleOnlyToParticipants() {
        LocalDate today = LocalDate.of(2026, 1, 2);
        EXPECTED.forEach((user, expected) -> {
            Set<Long> visible = DOCUMENTS.stream()
                    .filter(id -> approvals.findAccessibleDetailHeader(id, user, today).isPresent())
                    .collect(Collectors.toCollection(TreeSet::new));
            assertThat(visible).as("상세 user=%d", user).isEqualTo(new TreeSet<>(expected));
        });
    }

    @Test
    void latestActivityProbeAndUnionListAgreeWithTheAccessMatrix() {
        TransactionTemplate snapshot = new TransactionTemplate(transactionManager);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        EXPECTED.forEach((user, expected) -> {
            // 정확히 문서 수만큼 요청하면 최신 이력 구간(QueryDSL 접근 조건)에서 채워진다. 이력 시각이 가장 최신이다.
            RecordingStatementInspector.start();
            List<ApprovalActivityResponse> probed;
            List<String> statements;
            try {
                probed = snapshot.execute(ignored -> approvals.findLatestActivitiesByUserId(user, expected.size()));
            } finally {
                statements = RecordingStatementInspector.stop();
            }
            // 구간에서 덜 채우면 UNION으로 다시 읽어 결과가 맞아 보이므로, QueryDSL 조건 회귀를 가리지 않게 경로를 단언한다.
            assertThat(statements).as("대시보드 최근 활동은 최신 구간에서 끝나야 한다 user=%d", user)
                    .noneMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("with visible"));
            assertThat(ids(probed.stream().map(ApprovalActivityResponse::getApprovalId).toList()))
                    .as("대시보드 최근 활동 user=%d", user).isEqualTo(new TreeSet<>(expected));

            // 페이지 크기가 문서 수보다 크면 구간에서 채우지 못해 UNION(visible CTE)으로 읽는다.
            var page = snapshot.execute(ignored -> approvals.findRecentActivitiesByUserId(user, PageRequest.of(0, 50)));
            assertThat(ids(page.getContent().stream().map(ApprovalActivityResponse::getApprovalId).toList()))
                    .as("최근 활동 목록 user=%d", user).isEqualTo(new TreeSet<>(expected));
            assertThat(page.getTotalElements()).as("최근 활동 건수 user=%d", user).isEqualTo(expected.size());
        });
    }

    private static TreeSet<Long> ids(List<Long> ids) {
        return ids.stream().filter(DOCUMENTS::contains).collect(Collectors.toCollection(TreeSet::new));
    }

    private void document(long id, long writer, String status) {
        boolean draft = status.equals("DRAFT");
        jdbc.update("""
                insert into approvaltbl(approval_id,writer_id,title,content,approval_status,current_step,document_type,
                                        created_at,updated_at,submitted_at)
                values (?,?,?,'본문',?,?,'GENERAL_PROPOSAL','2099-01-01','2099-01-01',?)
                """, id, writer, KEYWORD + " " + id, status, draft ? null : 1, draft ? null : "2099-01-01");
        // 최신 이력 구간에 들어가도록 가장 늦은 시각을 쓴다.
        jdbc.update("""
                insert into approval_historytbl(approval_id,actor_id,action_step,action_type,created_at)
                values (?,?,0,'SUBMITTED','2099-01-01 09:00:00')
                """, id, writer);
    }

    private void line(long approvalId, long approver, Long processedBy, String status) {
        if (jdbc.queryForObject("select count(*) from usertbl where user_id = ?", Integer.class, approver) == 0) {
            jdbc.update("""
                    insert into usertbl(user_id,login_id,user_pass,user_name,employee_no,user_role,status,created_at,updated_at)
                    values (?,?,'not-a-login-credential','외부 결재자',?,'USER','ACTIVE','2026-01-01','2026-01-01')
                    """, approver, "access-matrix-" + approver, "ACCESS-" + approver);
        }
        jdbc.update("""
                insert into approval_linetbl(approval_id,approver_id,processed_by_id,approval_step,approval_status,created_at)
                values (?,?,?,1,?,'2099-01-01')
                """, approvalId, approver, processedBy, status);
    }

    private void cc(long approvalId, long user) {
        jdbc.update("insert into approval_cctbl(approval_id,user_id,created_at) values (?,?,'2099-01-01')", approvalId, user);
    }
}
