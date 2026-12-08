package com.example.sideworks.approval.service;

import com.example.sideworks.approval.attachment.dto.ApprovalAttachmentResponse;
import com.example.sideworks.approval.attachment.repository.ApprovalAttachmentRepository;
import com.example.sideworks.approval.dto.ApprovalActivityResponse;
import com.example.sideworks.approval.dto.ApprovalCcResponse;
import com.example.sideworks.approval.dto.ApprovalDashboardResponse;
import com.example.sideworks.approval.dto.ApprovalDetailHeaderResponse;
import com.example.sideworks.approval.dto.ApprovalDetailResponse;
import com.example.sideworks.approval.dto.ApprovalHistoryResponse;
import com.example.sideworks.approval.dto.ApprovalLineResponse;
import com.example.sideworks.approval.dto.ApprovalListResponse;
import com.example.sideworks.approval.entity.ApprovalLineStatus;
import com.example.sideworks.approval.entity.ApprovalStatus;
import com.example.sideworks.approval.repository.ApprovalRepository;
import com.example.sideworks.common.exception.BusinessException;
import com.example.sideworks.common.exception.ErrorCode;
import com.example.sideworks.user.entity.User;
import com.example.sideworks.user.entity.UserRole;
import com.example.sideworks.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

/**
 * 결재 문서의 조회 유스케이스(대시보드, 결재함 목록, 최근 활동, 검색, 상세)를 맡는다.
 * 상태를 바꾸는 작성·상신·결재 처리는 {@link ApprovalService}가 맡는다.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ApprovalQueryService {

    private static final int DASHBOARD_PENDING_SIZE = 4;
    private static final int DASHBOARD_ACTIVITY_SIZE = 5;

    private final ApprovalRepository approvalRepository;
    private final UserRepository userRepository;
    private final ApprovalAttachmentRepository attachmentRepository;
    private final Clock clock;

    // 최근 활동은 최신 이력 ID 조회와 접근 판정을 두 문장으로 나눠 실행하므로 같은 스냅샷이 필요하다.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApprovalDashboardResponse getDashboard(String loginId) {
        User user = findUserByLoginId(loginId);
        Long userId = user.getUserId();
        Page<ApprovalListResponse> pending = approvalRepository.findPendingByProcessorId(
                userId, today(), null, PageRequest.of(0, DASHBOARD_PENDING_SIZE));
        ApprovalDashboardResponse.Summary summary = new ApprovalDashboardResponse.Summary(
                pending.getTotalElements(),
                approvalRepository.countInProgressByWriterId(userId),
                approvalRepository.countDraftsByWriterId(userId),
                approvalRepository.countCcByUserId(userId));
        return new ApprovalDashboardResponse(summary, pending.getContent(),
                approvalRepository.findLatestActivitiesByUserId(userId, DASHBOARD_ACTIVITY_SIZE));
    }

    public Page<ApprovalListResponse> getManagedApprovals(String loginId, String keyword,
                                                         ApprovalStatus status, boolean blockedOnly, Pageable pageable) {
        User actor = findUserByLoginId(loginId);
        if (actor.getUserRole() != UserRole.SUPER_ADMIN) {
            throw new BusinessException(ErrorCode.APPROVAL_MANAGEMENT_FORBIDDEN);
        }
        return approvalRepository.findForManagement(keyword, status, blockedOnly, today(), pageable);
    }

    public Page<ApprovalListResponse> getDraftApprovals(String loginId, String keyword, Pageable pageable) {
        User writer = findUserByLoginId(loginId);

        return approvalRepository.findDraftsByWriterId(writer.getUserId(), keyword, pageable);
    }

    public Page<ApprovalListResponse> getSentApprovals(String loginId, String keyword, ApprovalStatus status, Pageable pageable) {
        User writer = findUserByLoginId(loginId);

        return approvalRepository.findSentByWriterId(writer.getUserId(), keyword, status, pageable);
    }

    public Page<ApprovalListResponse> getPendingApprovals(String loginId, String keyword, Pageable pageable) {
        User approver = findUserByLoginId(loginId);

        return approvalRepository.findPendingByProcessorId(approver.getUserId(), today(), keyword, pageable);
    }

    public Page<ApprovalListResponse> getProcessedApprovals(String loginId, String keyword, ApprovalStatus status, Pageable pageable) {
        User approver = findUserByLoginId(loginId);

        return approvalRepository.findProcessedByProcessorId(approver.getUserId(), keyword, status, pageable);
    }

    public Page<ApprovalListResponse> getCcApprovals(String loginId, String keyword, ApprovalStatus status, Pageable pageable) {
        User ccUser = findUserByLoginId(loginId);

        return approvalRepository.findCcByUserId(ccUser.getUserId(), keyword, status, pageable);
    }

    // 최근 활동은 최신 이력 ID 조회와 접근 판정을 두 문장으로 나눠 실행하므로 같은 스냅샷이 필요하다.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<ApprovalActivityResponse> getRecentActivities(String loginId, Pageable pageable) {
        User user = findUserByLoginId(loginId);

        return approvalRepository.findRecentActivitiesByUserId(user.getUserId(), pageable);
    }

    public Page<ApprovalListResponse> searchApprovals(
            String loginId,
            String keyword,
            Pageable pageable
    ) {
        if (keyword == null || keyword.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }

        User user = findUserByLoginId(loginId);
        boolean searchAll = user.getUserRole() == UserRole.SUPER_ADMIN;

        return approvalRepository.searchApprovals(
                user.getUserId(),
                searchAll,
                keyword.trim(),
                pageable
        );
    }

    public ApprovalDetailResponse getApprovalDetail(Long approvalId, String loginId) {
        User viewer = findUserByLoginId(loginId);
        LocalDate today = today();
        ApprovalDetailHeaderResponse header = findAccessibleDetailHeader(approvalId, viewer, today);

        List<ApprovalLineResponse> approvalLines = approvalRepository
                .findDetailLinesByApprovalId(approvalId, today);
        List<ApprovalCcResponse> ccUsers = approvalRepository
                .findDetailCcsByApprovalId(approvalId);
        List<ApprovalHistoryResponse> histories = approvalRepository
                .findDetailHistoriesByApprovalId(approvalId);
        List<ApprovalAttachmentResponse> attachments = attachmentRepository
                .findAllByApproval_ApprovalIdOrderByApprovalAttachmentIdAsc(approvalId)
                .stream()
                .map(ApprovalAttachmentResponse::from)
                .toList();

        return ApprovalDetailResponse.of(
                header,
                approvalLines,
                ccUsers,
                histories,
                attachments,
                canDecide(header, approvalLines, viewer)
        );
    }

    // 목록과 같은 규칙으로 계산한 현재 처리자(processorId)가 조회자이면 승인·반려 버튼을 보여준다.
    private boolean canDecide(ApprovalDetailHeaderResponse header, List<ApprovalLineResponse> lines, User viewer) {
        return header.getApprovalStatus() == ApprovalStatus.IN_PROGRESS && lines.stream()
                .anyMatch(line -> line.getApprovalStatus() == ApprovalLineStatus.PENDING
                        && viewer.getUserId().equals(line.getProcessorId()));
    }

    private ApprovalDetailHeaderResponse findAccessibleDetailHeader(
            Long approvalId,
            User viewer,
            LocalDate today
    ) {
        if (viewer.getUserRole() == UserRole.SUPER_ADMIN) {
            return approvalRepository
                    .findDetailHeaderByApprovalId(approvalId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.APPROVAL_NOT_FOUND));
        }

        return approvalRepository
                .findAccessibleDetailHeader(approvalId, viewer.getUserId(), today)
                .orElseThrow(() -> new BusinessException(ErrorCode.APPROVAL_NOT_FOUND));
    }

    private LocalDate today() {
        return LocalDate.now(clock);
    }

    private User findUserByLoginId(String loginId) {
        return userRepository.findByLoginId(loginId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER_NOT_FOUND));
    }
}
