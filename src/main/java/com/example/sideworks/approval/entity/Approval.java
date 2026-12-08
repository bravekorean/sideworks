package com.example.sideworks.approval.entity;

import com.example.sideworks.common.entity.BaseTimeEntity;
import com.example.sideworks.user.entity.User;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;

@Entity
@Table(name = "approvaltbl")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Approval extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "approval_id")
    private Long approvalId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "writer_id", nullable = false)
    private User writer;

    @Column(name = "title", nullable = false, length = 200)
    private String title;

    @Column(name = "content", nullable = false, columnDefinition = "LONGTEXT")
    private String content;

    @Enumerated(EnumType.STRING)
    @Column(name = "approval_status", nullable = false, length = 20)
    private ApprovalStatus approvalStatus;

    @Column(name = "current_step")
    private Integer currentStep;

    @Column(name = "submitted_at")
    private LocalDateTime submittedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "document_type_id")
    private ApprovalDocumentType documentType;

    // 전환 기간에는 기존 CHECK 제약의 업무 분류와 새 세부 종류 FK를 함께 기록한다.
    @Column(name = "document_type", nullable = false, length = 30)
    private String legacyDocumentType;

    public static Approval createDraft(User writer, String title, String content, ApprovalDocumentType documentType) {
        Approval approval = new Approval();
        approval.writer = writer;
        approval.title = title == null ? "" : title.trim();
        approval.content = content == null ? "" : content;
        approval.approvalStatus = ApprovalStatus.DRAFT;
        approval.currentStep = null;
        approval.assignDocumentType(documentType);

        return approval;
    }

    public boolean isDraft() {
        return approvalStatus == ApprovalStatus.DRAFT;
    }

    public void updateDraft(String title, String content, ApprovalDocumentType documentType) {
        this.title = title == null ? "" : title.trim();
        this.content = content == null ? "" : content;
        assignDocumentType(documentType);
    }

    private void assignDocumentType(ApprovalDocumentType documentType) {
        this.documentType = Objects.requireNonNull(documentType);
        this.legacyDocumentType = documentType.getBehaviorType() == DocumentBehaviorType.GENERAL
                ? "GENERAL_PROPOSAL" : documentType.getBehaviorType().name();
    }

    public void submit(LocalDateTime submittedAt) {
        this.approvalStatus = ApprovalStatus.IN_PROGRESS;
        this.currentStep = 1;
        this.submittedAt = submittedAt;
        this.completedAt = null;
    }

    /**
     * 최종 승인 때 연차 잔액을 바꾸는 휴가 신청·휴가 취소 문서인지 문서 행만으로 판단한다.
     * 문서 종류 FK를 따라가면 일반 SELECT가 실행되어 결재 처리의 스냅샷이 잠금보다 먼저 고정된다.
     */
    public boolean changesLeaveBalance() {
        return DocumentBehaviorType.LEAVE_REQUEST.name().equals(legacyDocumentType)
                || DocumentBehaviorType.LEAVE_CANCELLATION.name().equals(legacyDocumentType);
    }

    /**
     * 문서 행의 업무 분류({@code document_type})를 세부 종류의 동작 유형으로 읽는다. 일반 문서와 알 수 없는 값은 비어 있다.
     * {@link #changesLeaveBalance()}와 같은 이유로 문서 종류 FK를 따라가지 않는다.
     */
    public Optional<DocumentBehaviorType> rowBehaviorType() {
        for (DocumentBehaviorType type : DocumentBehaviorType.values()) {
            if (type != DocumentBehaviorType.GENERAL && type.name().equals(legacyDocumentType)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }

    public boolean isInProgress() {
        return approvalStatus == ApprovalStatus.IN_PROGRESS;
    }

    public void moveToNextStep(Integer nextStep) {
        validateInProgress();
        this.currentStep = nextStep;
    }

    public void complete(LocalDateTime completedAt) {
        validateInProgress();
        this.approvalStatus = ApprovalStatus.APPROVED;
        this.completedAt = completedAt;
    }

    public void reject(LocalDateTime completedAt) {
        validateInProgress();
        this.approvalStatus = ApprovalStatus.REJECTED;
        this.completedAt = completedAt;
    }

    public boolean isWriter(Long userId) {
        return writer.getUserId().equals(userId);
    }

    public void cancel(LocalDateTime completedAt) {
        validateInProgress();
        this.approvalStatus = ApprovalStatus.CANCELED;
        this.completedAt = completedAt;
    }

    public void terminate(LocalDateTime completedAt) {
        validateInProgress();
        this.approvalStatus = ApprovalStatus.TERMINATED;
        this.completedAt = completedAt;
    }

    private void validateInProgress() {
        if (!isInProgress()) {
            throw new IllegalStateException("진행 중인 결재 문서만 상태를 변경할 수 있습니다.");
        }
    }
}
