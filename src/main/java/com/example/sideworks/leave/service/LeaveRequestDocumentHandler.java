package com.example.sideworks.leave.service;

import com.example.sideworks.approval.entity.Approval;
import com.example.sideworks.approval.entity.DocumentBehaviorType;
import com.example.sideworks.approval.handler.ApprovalDocumentHandler;
import com.example.sideworks.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 휴가 신청 문서: 최종 승인에서만 연차를 차감한다. 반려·회수·강제 종료는 차감 전이므로 바꿀 데이터가 없다. */
@Component
@RequiredArgsConstructor
class LeaveRequestDocumentHandler implements ApprovalDocumentHandler {

    private final LeaveRequestService leaveRequests;

    @Override
    public DocumentBehaviorType behaviorType() {
        return DocumentBehaviorType.LEAVE_REQUEST;
    }

    @Override
    public void onApproved(Approval approval, User actor, boolean finalStep) {
        if (finalStep) leaveRequests.onFinalApproval(approval, actor);
    }
}
