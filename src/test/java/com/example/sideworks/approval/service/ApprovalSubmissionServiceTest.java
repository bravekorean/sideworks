package com.example.sideworks.approval.service;

import com.example.sideworks.approval.entity.Approval;
import com.example.sideworks.approval.entity.ApprovalActionType;
import com.example.sideworks.approval.entity.ApprovalCc;
import com.example.sideworks.approval.entity.ApprovalDocumentTypeFixtures;
import com.example.sideworks.approval.entity.ApprovalHistory;
import com.example.sideworks.approval.entity.ApprovalLine;
import com.example.sideworks.approval.entity.ApprovalLineStatus;
import com.example.sideworks.approval.entity.ApprovalStatus;
import com.example.sideworks.approval.entity.DocumentBehaviorType;
import com.example.sideworks.approval.repository.ApprovalCcRepository;
import com.example.sideworks.approval.repository.ApprovalHistoryRepository;
import com.example.sideworks.approval.repository.ApprovalLineRepository;
import com.example.sideworks.notification.service.ApprovalNotificationWorkflow;
import com.example.sideworks.user.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class ApprovalSubmissionServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-08T01:00:00Z"), ZoneId.of("Asia/Seoul"));

    @Mock ApprovalLineRepository lines;
    @Mock ApprovalCcRepository ccs;
    @Mock ApprovalHistoryRepository histories;
    @Mock ApprovalNotificationWorkflow notifications;
    private ApprovalSubmissionService service;
    private User writer;

    @BeforeEach
    void setUp() {
        service = new ApprovalSubmissionService(lines, ccs, histories, notifications, CLOCK);
        writer = mock(User.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void 결재선을_순서대로_만들고_첫_단계만_대기로_둔다() {
        Approval approval = draft();
        User first = mock(User.class);
        User second = mock(User.class);
        User cc = mock(User.class);

        ApprovalSubmissionService.Submission submission = service.submit(approval, List.of(first, second), List.of(cc));

        assertThat(approval.getApprovalStatus()).isEqualTo(ApprovalStatus.IN_PROGRESS);
        assertThat(approval.getCurrentStep()).isOne();
        assertThat(approval.getSubmittedAt()).isEqualTo(LocalDateTime.now(CLOCK));
        ArgumentCaptor<List<ApprovalLine>> savedLines = ArgumentCaptor.forClass(List.class);
        verify(lines).saveAll(savedLines.capture());
        assertThat(savedLines.getValue()).extracting(ApprovalLine::getApprover).containsExactly(first, second);
        assertThat(savedLines.getValue()).extracting(ApprovalLine::getApprovalStep).containsExactly(1, 2);
        assertThat(savedLines.getValue()).extracting(ApprovalLine::getApprovalStatus)
                .containsExactly(ApprovalLineStatus.PENDING, ApprovalLineStatus.WAITING);
        ArgumentCaptor<List<ApprovalCc>> savedCcs = ArgumentCaptor.forClass(List.class);
        verify(ccs).saveAll(savedCcs.capture());
        assertThat(savedCcs.getValue()).extracting(ApprovalCc::getCcUser).containsExactly(cc);
        ArgumentCaptor<ApprovalHistory> history = ArgumentCaptor.forClass(ApprovalHistory.class);
        verify(histories).save(history.capture());
        assertThat(history.getValue().getActor()).isSameAs(writer);
        assertThat(history.getValue().getActionStep()).isZero();
        assertThat(history.getValue().getActionType()).isEqualTo(ApprovalActionType.SUBMITTED);
        assertThat(submission.firstLine()).isSameAs(savedLines.getValue().getFirst());
        verifyNoInteractions(notifications);

        service.notifySubmitted(submission);
        verify(notifications).onSubmitted(approval, submission.firstLine(), List.of(cc));
    }

    @Test
    void 참조자가_없으면_참조를_저장하지_않는다() {
        service.submit(draft(), List.of(mock(User.class)), List.of());

        verify(ccs, never()).saveAll(any());
    }

    @Test
    void 임시저장_문서가_아니면_상신하지_않는다() {
        Approval approval = draft();
        service.submit(approval, List.of(mock(User.class)), List.of());

        assertThatThrownBy(() -> service.submit(approval, List.of(mock(User.class)), List.of()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 결재자가_없으면_상신하지_않는다() {
        Approval approval = draft();

        assertThatThrownBy(() -> service.submit(approval, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(approval.isDraft()).isTrue();
        verifyNoInteractions(lines, ccs, histories);
    }

    private Approval draft() {
        return Approval.createDraft(writer, "제목", "본문",
                ApprovalDocumentTypeFixtures.type(1L, "GENERAL", DocumentBehaviorType.GENERAL, true));
    }
}
