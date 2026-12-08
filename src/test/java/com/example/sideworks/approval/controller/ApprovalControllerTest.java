package com.example.sideworks.approval.controller;

import com.example.sideworks.approval.dto.ApprovalDetailHeaderResponse;
import com.example.sideworks.approval.dto.ApprovalDetailResponse;
import com.example.sideworks.approval.dto.ApprovalActivityResponse;
import com.example.sideworks.approval.dto.ApprovalDashboardResponse;
import com.example.sideworks.approval.dto.ApprovalListResponse;
import com.example.sideworks.approval.entity.ApprovalActionType;
import com.example.sideworks.approval.entity.ApprovalStatus;
import com.example.sideworks.approval.service.ApprovalQueryService;
import com.example.sideworks.approval.service.ApprovalService;
import com.example.sideworks.auth.jwt.JwtTokenProvider;
import com.example.sideworks.common.exception.BusinessException;
import com.example.sideworks.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ApprovalController.class)
@AutoConfigureMockMvc(addFilters = false)
class ApprovalControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ApprovalService approvalService;

    @MockitoBean
    private ApprovalQueryService approvalQueryService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @Test
    void 대시보드는_요청의_대상_ID가_아닌_인증_사용자로_조회한다() throws Exception {
        var pending = new ApprovalListResponse(10L, "구매 요청", 3L, "작성자",
                ApprovalStatus.IN_PROGRESS, 1, null, null, null);
        var activity = new ApprovalActivityResponse(31L, 10L, "구매 요청", 2L, "결재자",
                1, ApprovalActionType.APPROVED, LocalDateTime.of(2026, 11, 25, 9, 0));
        when(approvalQueryService.getDashboard("viewer")).thenReturn(new ApprovalDashboardResponse(
                new ApprovalDashboardResponse.Summary(7, 3, 4, 5), List.of(pending), List.of(activity)));

        mockMvc.perform(get("/api/approvals/dashboard")
                        .param("userId", "999").param("size", "1000")
                        .principal(authentication()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.pending").value(7))
                .andExpect(jsonPath("$.summary.inProgress").value(3))
                .andExpect(jsonPath("$.summary.drafts").value(4))
                .andExpect(jsonPath("$.summary.cc").value(5))
                .andExpect(jsonPath("$.pendingApprovals[0].approvalId").value(10))
                .andExpect(jsonPath("$.recentActivities[0].approvalHistoryId").value(31))
                .andExpect(jsonPath("$.recentActivities[0].createdAt").value("2026-11-25T09:00:00"))
                .andExpect(jsonPath("$.content").doesNotExist());
        verify(approvalQueryService).getDashboard("viewer");
    }

    @Test
    void 관리_목록의_비활성_필터와_페이지_조건을_서비스에_전달한다() throws Exception {
        var pageable = PageRequest.of(0, 20);
        when(approvalQueryService.getManagedApprovals("admin", null, null, true, pageable))
                .thenReturn(new PageImpl<>(List.of(), pageable, 0));
        mockMvc.perform(get("/api/approvals/manage").param("blockedOnly", "true")
                        .principal(new UsernamePasswordAuthenticationToken("admin", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("totalElements").value(0));
        verify(approvalQueryService).getManagedApprovals("admin", null, null, true, pageable);
    }

    @ParameterizedTest
    @CsvSource({"1205, LOCK_WAIT_TIMEOUT", "1213, LOCK_DEADLOCK", "0, CONCURRENT_MODIFICATION"})
    void 승인_중_DB_잠금_충돌을_409와_구분된_오류_코드로_반환한다(int mysqlError, ErrorCode expected) throws Exception {
        doThrow(new CannotAcquireLockException("Lock conflict", new SQLException("Lock conflict", null, mysqlError)))
                .when(approvalService).approveApproval(eq(10L), eq("approver"), any());

        mockMvc.perform(post("/api/approvals/10/approve")
                        .principal(new UsernamePasswordAuthenticationToken("approver", null)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(expected.getCode()))
                .andExpect(jsonPath("$.message").value(expected.getMessage()));
    }

    @Test
    void 관리_목록_권한_거부는_403으로_반환한다() throws Exception {
        when(approvalQueryService.getManagedApprovals("user", null, null, false, PageRequest.of(0, 20)))
                .thenThrow(new BusinessException(ErrorCode.APPROVAL_MANAGEMENT_FORBIDDEN));
        mockMvc.perform(get("/api/approvals/manage")
                        .principal(new UsernamePasswordAuthenticationToken("user", null)))
                .andExpect(status().isForbidden());
    }

    @Test
    void 결재_상세_조회에_성공하면_문서와_하위_목록을_반환한다() throws Exception {
        Long approvalId = 10L;
        LocalDateTime now = LocalDateTime.of(2026, 7, 12, 12, 0);
        ApprovalDetailHeaderResponse header = new ApprovalDetailHeaderResponse(
                approvalId,
                1L,
                "작성자",
                "제목",
                "본문",
                ApprovalStatus.IN_PROGRESS,
                1,
                now,
                now,
                now,
                null, 1L, "품의서", com.example.sideworks.approval.entity.DocumentBehaviorType.GENERAL
        );
        ApprovalDetailResponse response = ApprovalDetailResponse.of(
                header,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                false
        );

        when(approvalQueryService.getApprovalDetail(approvalId, "viewer"))
                .thenReturn(response);

        mockMvc.perform(get("/api/approvals/{approvalId}", approvalId)
                        .principal(authentication()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approvalId").value(approvalId))
                .andExpect(jsonPath("$.content").value("본문"))
                .andExpect(jsonPath("$.documentTypeId").value(1))
                .andExpect(jsonPath("$.documentTypeName").value("품의서"))
                .andExpect(jsonPath("$.documentBehaviorType").value("GENERAL"))
                .andExpect(jsonPath("$.approvalLines").isArray())
                .andExpect(jsonPath("$.approvalLines").isEmpty())
                .andExpect(jsonPath("$.ccUsers").isEmpty())
                .andExpect(jsonPath("$.histories").isEmpty());
    }

    @Test
    void 존재하지_않거나_권한이_없는_문서는_404를_반환한다() throws Exception {
        Long approvalId = 999L;

        when(approvalQueryService.getApprovalDetail(approvalId, "viewer"))
                .thenThrow(new BusinessException(ErrorCode.APPROVAL_NOT_FOUND));

        mockMvc.perform(get("/api/approvals/{approvalId}", approvalId)
                        .principal(authentication()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("APPROVAL_NOT_FOUND"));
    }

    @Test
    void 현재_결재자는_문서를_승인할_수_있다() throws Exception {
        Long approvalId = 10L;

        mockMvc.perform(post("/api/approvals/{approvalId}/approve", approvalId)
                        .principal(authentication())
                        .contentType("application/json")
                        .content("{\"comment\":\"확인 완료\"}"))
                .andExpect(status().isNoContent());

        verify(approvalService).approveApproval(
                org.mockito.ArgumentMatchers.eq(approvalId),
                org.mockito.ArgumentMatchers.eq("viewer"),
                org.mockito.ArgumentMatchers.argThat(request -> "확인 완료".equals(request.getComment()))
        );
    }

    @Test
    void 현재_결재자는_반려_사유와_함께_문서를_반려할_수_있다() throws Exception {
        Long approvalId = 10L;

        mockMvc.perform(post("/api/approvals/{approvalId}/reject", approvalId)
                        .principal(authentication())
                        .contentType("application/json")
                        .content("{\"comment\":\"자료 보완 필요\"}"))
                .andExpect(status().isNoContent());

        verify(approvalService).rejectApproval(
                org.mockito.ArgumentMatchers.eq(approvalId),
                org.mockito.ArgumentMatchers.eq("viewer"),
                org.mockito.ArgumentMatchers.argThat(request -> "자료 보완 필요".equals(request.getComment()))
        );
    }

    @Test
    void 작성자는_진행_중인_문서의_상신을_취소할_수_있다() throws Exception {
        Long approvalId = 10L;

        mockMvc.perform(post("/api/approvals/{approvalId}/cancel", approvalId)
                        .principal(authentication()))
                .andExpect(status().isNoContent());

        verify(approvalService).cancelApproval(approvalId, "viewer");
    }

    @Test
    void 최근_결재_활동을_페이지_형식으로_조회한다() throws Exception {
        LocalDateTime createdAt = LocalDateTime.of(2026, 8, 30, 9, 30);
        ApprovalActivityResponse activity = new ApprovalActivityResponse(
                31L,
                10L,
                "비품 구매 요청",
                2L,
                "홍길동",
                1,
                ApprovalActionType.APPROVED,
                createdAt
        );
        PageRequest pageable = PageRequest.of(0, 5);

        when(approvalQueryService.getRecentActivities("viewer", pageable))
                .thenReturn(new PageImpl<>(List.of(activity), pageable, 1));

        mockMvc.perform(get("/api/approvals/activities")
                        .param("page", "0")
                        .param("size", "5")
                        .principal(authentication()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].approvalHistoryId").value(31L))
                .andExpect(jsonPath("$.content[0].approvalId").value(10L))
                .andExpect(jsonPath("$.content[0].actorName").value("홍길동"))
                .andExpect(jsonPath("$.content[0].actionType").value("APPROVED"))
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void 통합_검색은_키워드와_페이지_조건을_전달한다() throws Exception {
        PageRequest pageable = PageRequest.of(0, 20);
        ApprovalListResponse result = new ApprovalListResponse(
                10L,
                "비품 구매 요청",
                1L,
                "작성자",
                ApprovalStatus.IN_PROGRESS,
                1,
                LocalDateTime.of(2026, 8, 31, 10, 0),
                LocalDateTime.of(2026, 8, 31, 10, 5),
                null
        );

        when(approvalQueryService.searchApprovals("viewer", "비품", pageable))
                .thenReturn(new PageImpl<>(List.of(result), pageable, 1));

        mockMvc.perform(get("/api/approvals/search")
                        .param("keyword", "비품")
                        .param("page", "0")
                        .param("size", "20")
                        .principal(authentication()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].approvalId").value(10L))
                .andExpect(jsonPath("$.content[0].title").value("비품 구매 요청"))
                .andExpect(jsonPath("$.totalElements").value(1));

        verify(approvalQueryService).searchApprovals("viewer", "비품", pageable);
    }

    private UsernamePasswordAuthenticationToken authentication() {
        return new UsernamePasswordAuthenticationToken("viewer", null, List.of());
    }
}
