package com.example.sideworks.approval.service;

import com.example.sideworks.approval.entity.Approval;
import com.example.sideworks.approval.entity.ApprovalActionType;
import com.example.sideworks.approval.entity.ApprovalCc;
import com.example.sideworks.approval.entity.ApprovalHistory;
import com.example.sideworks.approval.entity.ApprovalLine;
import com.example.sideworks.approval.entity.ApprovalLineStatus;
import com.example.sideworks.approval.repository.ApprovalCcRepository;
import com.example.sideworks.approval.repository.ApprovalHistoryRepository;
import com.example.sideworks.approval.repository.ApprovalLineRepository;
import com.example.sideworks.notification.service.ApprovalNotificationWorkflow;
import com.example.sideworks.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 일반 결재·휴가 신청·휴가 취소·근태 정정이 공유하는 상신 절차다.
 * 문서 생성, 참여자 조회·검증, 첨부와 업무 데이터 저장은 경로마다 순서와 오류 코드가 달라 호출하는 쪽에 둔다.
 * 여기서는 이미 저장된 DRAFT 문서를 진행 중으로 바꾸고 결재선·참조·상신 이력을 저장하는 부분만 맡는다.
 */
@Service
@RequiredArgsConstructor
public class ApprovalSubmissionService {

    private static final int SUBMISSION_ACTION_STEP = 0;
    private static final int FIRST_APPROVAL_STEP = 1;

    private final ApprovalLineRepository lines;
    private final ApprovalCcRepository ccs;
    private final ApprovalHistoryRepository histories;
    private final ApprovalNotificationWorkflow notificationWorkflow;
    private final Clock clock;

    /** 상신 결과. 업무 데이터 저장이 끝난 뒤 {@link #notifySubmitted(Submission)}에 넘긴다. */
    public record Submission(Approval approval, ApprovalLine firstLine, List<User> ccUsers) {}

    /**
     * DRAFT 문서를 상신한다. 결재선은 {@code approvers} 순서대로 1단계부터 만들고 첫 단계만 PENDING으로 둔다.
     * 참여자 검증은 호출하는 쪽이 끝냈다고 본다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Submission submit(Approval approval, List<User> approvers, List<User> ccUsers) {
        if (!approval.isDraft()) {
            throw new IllegalStateException("임시저장 문서만 상신할 수 있습니다.");
        }
        if (approvers.isEmpty()) {
            throw new IllegalArgumentException("결재자가 한 명 이상 필요합니다.");
        }

        approval.submit(LocalDateTime.now(clock));
        List<ApprovalLine> approvalLines = createLines(approval, approvers);
        lines.saveAll(approvalLines);
        if (!ccUsers.isEmpty()) {
            ccs.saveAll(ccUsers.stream().map(ccUser -> ApprovalCc.create(approval, ccUser)).toList());
        }
        histories.save(ApprovalHistory.create(
                approval, approval.getWriter(), SUBMISSION_ACTION_STEP, ApprovalActionType.SUBMITTED, null));

        return new Submission(approval, approvalLines.getFirst(), List.copyOf(ccUsers));
    }

    /**
     * 첫 처리자와 참조자에게 상신 알림을 남긴다. 휴가·근태 문서는 업무 데이터 저장(중복 신청 유니크 검사 포함)이
     * 끝난 뒤 호출해, 상신이 거절되는 요청에 알림 행이 만들어지는 순서를 피한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifySubmitted(Submission submission) {
        notificationWorkflow.onSubmitted(submission.approval(), submission.firstLine(), submission.ccUsers());
    }

    private List<ApprovalLine> createLines(Approval approval, List<User> approvers) {
        List<ApprovalLine> approvalLines = new ArrayList<>(approvers.size());
        for (int index = 0; index < approvers.size(); index++) {
            approvalLines.add(ApprovalLine.create(
                    approval,
                    approvers.get(index),
                    index + FIRST_APPROVAL_STEP,
                    index == 0 ? ApprovalLineStatus.PENDING : ApprovalLineStatus.WAITING
            ));
        }
        return approvalLines;
    }
}
