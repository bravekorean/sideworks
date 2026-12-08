package com.example.sideworks.approval.handler;

import com.example.sideworks.approval.entity.Approval;
import com.example.sideworks.approval.entity.DocumentBehaviorType;
import com.example.sideworks.user.entity.User;

/**
 * 문서 종류별 업무 데이터(연차, 근태 등)를 결재 처리 결과에 맞춰 바꾸는 확장점이다.
 * approval 패키지는 이 인터페이스만 알고, 휴가·근태 모듈이 구현해 빈으로 등록한다.
 *
 * <p>모든 메서드는 결재 처리와 같은 트랜잭션 안에서 동기로 호출된다. 이벤트나 커밋 후 처리로 바꾸면
 * 문서 → 작성자 잠금 순서와 "업무 검증이 실패하면 결재 상태도 롤백"하는 동작이 깨지므로 그렇게 하지 않는다.
 * 호출 시점의 문서는 잠긴 상태이고 상태 전이(승인·반려·회수·종료) 전이다.
 */
public interface ApprovalDocumentHandler {

    /** 처리할 문서 종류. 문서 행의 {@code document_type} 값으로 고르므로 종류 FK를 따라가지 않는다. */
    DocumentBehaviorType behaviorType();

    /**
     * 결재선 한 단계가 승인될 때 호출한다.
     *
     * @param finalStep 이 승인으로 문서가 최종 승인되는지 여부. 연차 차감·복원처럼 한 번만 해야 하는 처리는 이때만 한다.
     */
    default void onApproved(Approval approval, User actor, boolean finalStep) {
    }

    /** 문서가 반려될 때 호출한다. */
    default void onRejected(Approval approval, User actor) {
    }

    /** 작성자 회수나 관리자 강제 종료로 문서가 처리 없이 끝날 때 호출한다. */
    default void onClosed(Approval approval) {
    }
}
