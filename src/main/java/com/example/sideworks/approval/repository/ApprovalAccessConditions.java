package com.example.sideworks.approval.repository;

import com.example.sideworks.approval.entity.ApprovalStatus;
import com.example.sideworks.approval.entity.QApproval;
import com.example.sideworks.approval.entity.QApprovalCc;
import com.example.sideworks.approval.entity.QApprovalLine;
import com.querydsl.core.types.Expression;
import com.querydsl.core.types.dsl.BooleanExpression;
import com.querydsl.core.types.dsl.Expressions;
import com.querydsl.jpa.JPAExpressions;

/**
 * 문서 열람 범위(참여자 규칙)를 한곳에 둔다.
 *
 * <p>규칙: 작성자는 자기 문서를 모두 본다. 상신된 문서(DRAFT가 아님)는 결재선의 원 결재자·실제 처리자(processed_by)와
 * 참조자도 본다. 대결 기간 중 "지금 처리할 사람" 권한은 상세 조회에서만 따로 더한다(ApprovalRepositoryImpl.isCurrentProcessorOf).
 *
 * <p>같은 규칙을 세 형태로 쓴다. 규칙을 바꿀 때는 세 곳을 함께 바꾸고 ApprovalAccessConditionIntegrationTest,
 * RecentActivityDeepPageIntegrationTest로 확인한다.
 * <ol>
 *     <li>{@link #participantOf}: QueryDSL. 검색·상세·대시보드 최근 활동</li>
 *     <li>{@link #NATIVE_PARTICIPANT_CONDITION}: 네이티브 SQL의 EXISTS 형태. 깊은 페이지의 최신 이력 구간 판정</li>
 *     <li>{@link #NATIVE_VISIBLE_APPROVALS_CTE}: 네이티브 SQL의 UNION 형태. 역할별 인덱스로 접근 문서 집합을 모은다.
 *         JPQL/QueryDSL은 UNION·CTE를 만들지 않아 이 형태만 네이티브로 둔다.</li>
 * </ol>
 */
final class ApprovalAccessConditions {

    private static final QApprovalLine LINE = new QApprovalLine("accessLine");
    private static final QApprovalCc CC = new QApprovalCc("accessCc");

    /** 네이티브 SQL에서 문서 별칭 {@code a}와 파라미터 {@code :userId}를 쓰는 참여자 조건(EXISTS 형태). */
    static final String NATIVE_PARTICIPANT_CONDITION = """
            (a.writer_id = :userId
               or (a.approval_status <> 'DRAFT' and (
                    exists (select 1 from approval_linetbl l where l.approval_id = a.approval_id
                            and (l.approver_id = :userId or l.processed_by_id = :userId))
                    or exists (select 1 from approval_cctbl c where c.approval_id = a.approval_id
                            and c.user_id = :userId))))""";

    /** 접근 가능한 문서 ID 집합(UNION 형태). 파라미터 {@code :userId}. 뒤에 다른 CTE를 이어 붙일 수 있다. */
    static final String NATIVE_VISIBLE_APPROVALS_CTE = """
            with visible as (
                select a.approval_id from approvaltbl a where a.writer_id = :userId
                union
                select l.approval_id from approval_linetbl l
                join approvaltbl a on a.approval_id = l.approval_id
                where l.approver_id = :userId and a.approval_status <> 'DRAFT'
                union
                select l.approval_id from approval_linetbl l
                join approvaltbl a on a.approval_id = l.approval_id
                where l.processed_by_id = :userId and a.approval_status <> 'DRAFT'
                union
                select c.approval_id from approval_cctbl c
                join approvaltbl a on a.approval_id = c.approval_id
                where c.user_id = :userId and a.approval_status <> 'DRAFT'
            )
            """;

    private ApprovalAccessConditions() {
    }

    /** 쿼리의 문서 행 {@code doc}에 userId가 참여자로 접근할 수 있는가. 결재선·참조는 문서 경로로 상관한다. */
    static BooleanExpression participantOf(QApproval doc, Long userId) {
        return participantOf(doc, doc.approvalId, userId);
    }

    /**
     * 문서 ID가 정해진 단건 조회용. 결재선·참조 하위 쿼리를 바인딩한 문서 ID로 좁힌다.
     * 바깥 쿼리도 같은 ID로 문서를 고정해야 한다.
     */
    static BooleanExpression participantOf(QApproval doc, Long approvalId, Long userId) {
        return participantOf(doc, Expressions.constant(approvalId), userId);
    }

    private static BooleanExpression participantOf(QApproval doc, Expression<Long> approvalId, Long userId) {
        BooleanExpression isLineParticipant = JPAExpressions.selectOne()
                .from(LINE)
                .where(LINE.approval.approvalId.eq(approvalId),
                        LINE.approver.userId.eq(userId).or(LINE.processedBy.userId.eq(userId)))
                .exists();
        BooleanExpression isCcUser = JPAExpressions.selectOne()
                .from(CC)
                .where(CC.approval.approvalId.eq(approvalId), CC.ccUser.userId.eq(userId))
                .exists();
        return doc.writer.userId.eq(userId)
                .or(doc.approvalStatus.ne(ApprovalStatus.DRAFT).and(isLineParticipant.or(isCcUser)));
    }
}
