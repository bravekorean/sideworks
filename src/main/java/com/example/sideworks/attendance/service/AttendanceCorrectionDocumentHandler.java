package com.example.sideworks.attendance.service;

import com.example.sideworks.approval.entity.Approval;
import com.example.sideworks.approval.entity.DocumentBehaviorType;
import com.example.sideworks.approval.handler.ApprovalDocumentHandler;
import com.example.sideworks.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 근태 정정 문서: 승인하면 근태를 고치고, 반려·회수·강제 종료되면 진행 중 표시만 푼다.
 * 정정 문서는 인사 결재자 한 명만 두므로 단계 승인이 곧 최종 승인이다. 기존 동작대로 단계마다 처리 권한을 확인한다.
 */
@Component
@RequiredArgsConstructor
class AttendanceCorrectionDocumentHandler implements ApprovalDocumentHandler {

    private final AttendanceCorrectionService corrections;

    @Override
    public DocumentBehaviorType behaviorType() {
        return DocumentBehaviorType.ATTENDANCE_CORRECTION;
    }

    @Override
    public void onApproved(Approval approval, User actor, boolean finalStep) {
        corrections.onDecision(approval, actor, true);
    }

    @Override
    public void onRejected(Approval approval, User actor) {
        corrections.onDecision(approval, actor, false);
    }

    @Override
    public void onClosed(Approval approval) {
        corrections.onCancel(approval.getApprovalId());
    }
}
