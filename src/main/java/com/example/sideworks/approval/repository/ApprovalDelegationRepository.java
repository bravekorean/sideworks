package com.example.sideworks.approval.repository;

import com.example.sideworks.approval.entity.ApprovalDelegation;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

public interface ApprovalDelegationRepository extends JpaRepository<ApprovalDelegation, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from ApprovalDelegation d where d.delegator.userId = :delegatorId "
            + "and d.canceledAt is null and d.startDate <= :endDate and d.endDate >= :startDate")
    List<ApprovalDelegation> findOverlappingForUpdate(@Param("delegatorId") Long delegatorId,
                                                       @Param("startDate") LocalDate startDate,
                                                       @Param("endDate") LocalDate endDate);

    @Modifying
    @Query("update ApprovalDelegation d set d.canceledAt = :at where d.approvalDelegationId = :id and d.canceledAt is null")
    int cancelIfActive(@Param("id") Long id, @Param("at") LocalDateTime at);

    // 처리 API 전용: 문서 잠금 뒤 잠금 읽기로 최신 커밋(취소 포함)을 본다. 취소 트랜잭션이 진행 중이면 커밋까지 기다린다.
    @EntityGraph(attributePaths = "delegatee")
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select d from ApprovalDelegation d where d.delegator.userId = :delegatorId "
            + "and d.canceledAt is null and d.startDate <= :today and d.endDate >= :today")
    List<ApprovalDelegation> findActiveForUpdate(@Param("delegatorId") Long delegatorId,
                                                 @Param("today") LocalDate today);

    // 처리 전 사전 검사 전용 비잠금 조회: 오늘 유효한 위임의 대결자 ID만 읽는다. 최종 판단은 잠금 뒤 findActiveForUpdate가 한다.
    @Query("select d.delegatee.userId from ApprovalDelegation d where d.delegator.userId in :delegatorIds "
            + "and d.canceledAt is null and d.startDate <= :today and d.endDate >= :today")
    List<Long> findActiveDelegateeIds(@Param("delegatorIds") Collection<Long> delegatorIds,
                                      @Param("today") LocalDate today);

    @EntityGraph(attributePaths = {"delegator", "delegatee", "creator"})
    List<ApprovalDelegation> findByDelegator_UserIdOrderByStartDateDescApprovalDelegationIdDesc(Long delegatorId);
}
