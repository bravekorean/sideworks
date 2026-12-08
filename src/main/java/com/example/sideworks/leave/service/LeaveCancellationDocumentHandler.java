package com.example.sideworks.leave.service;

import com.example.sideworks.approval.entity.Approval;
import com.example.sideworks.approval.entity.DocumentBehaviorType;
import com.example.sideworks.approval.handler.ApprovalDocumentHandler;
import com.example.sideworks.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 휴가 취소 문서: 최종 승인에서만 연차를 복원하고, 반려·회수·강제 종료되면 진행 중 표시만 푼다. */
@Component
@RequiredArgsConstructor
class LeaveCancellationDocumentHandler implements ApprovalDocumentHandler {

    private final LeaveCancellationService leaveCancellations;

    @Override
    public DocumentBehaviorType behaviorType() {
        return DocumentBehaviorType.LEAVE_CANCELLATION;
    }

    @Override
    public void onApproved(Approval approval, User actor, boolean finalStep) {
        if (finalStep) leaveCancellations.onDecision(approval, actor, true);
    }

    @Override
    public void onRejected(Approval approval, User actor) {
        leaveCancellations.onDecision(approval, actor, false);
    }

    @Override
    public void onClosed(Approval approval) {
        leaveCancellations.onCancel(approval.getApprovalId());
    }
}
