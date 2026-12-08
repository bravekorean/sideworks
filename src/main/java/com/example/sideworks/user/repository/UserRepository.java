package com.example.sideworks.user.repository;

import com.example.sideworks.user.entity.User;
import com.example.sideworks.user.entity.UserRole;
import com.example.sideworks.user.entity.UserStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.LocalDate;
import java.util.Collection;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {
    @EntityGraph(attributePaths = {"department", "position"})
    Page<User> findAllByStatusAndDepartment_DepartmentIdOrderByUserNameAscUserIdAsc(
            UserStatus status, Long departmentId, Pageable pageable);

    @EntityGraph(attributePaths = {"department", "position"})
    Page<User> findAllByStatusOrderByUserNameAscUserIdAsc(UserStatus status, Pageable pageable);

    @EntityGraph(attributePaths = {"department", "position"})
    List<User> findAllByUserIdIn(Collection<Long> userIds);
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.loginId = :loginId")
    Optional<User> lockLeaveOwner(@Param("loginId") String loginId);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.userId = :userId")
    Optional<User> lockLeaveOwnerById(@Param("userId") Long userId);

    /**
     * 결재 문서 작성자의 사용자 행을 잠그고 그 ID를 돌려준다. 휴가 문서 결재 처리에서 연차 잔액 소유자를 잠글 때 쓴다.
     * 엔티티를 읽지 않고 잠금 읽기만 하므로 REPEATABLE READ 스냅샷을 만들지 않는다. 조인한 문서 행도 잠금 대상에
     * 포함해야 한다. {@code FOR UPDATE OF u}처럼 일부 테이블만 잠그면 나머지 테이블은 일반 읽기가 되어
     * 사용자 잠금을 기다리기 전에 스냅샷이 고정된다. 문서 행은 호출 전에 이미 같은 트랜잭션이 잠근 행이다.
     */
    @Query(nativeQuery = true, value = """
            select u.user_id
            from approvaltbl a
            join usertbl u on u.user_id = a.writer_id
            where a.approval_id = :approvalId
            for update
            """)
    Optional<Long> lockWriterOfApproval(@Param("approvalId") Long approvalId);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.userId = :userId")
    Optional<User> lockDelegator(@Param("userId") Long userId);


    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.userId = :id")
    Optional<User> lockAttendanceOwner(@Param("id") Long id);

    List<User> findAllByStatusAndUserRoleInOrderByUserNameAsc(UserStatus status,
            Collection<UserRole> roles);

    @EntityGraph(attributePaths = {"department", "position"})
    @Query("""
            select u from User u left join u.department d
            where u.status = :status
              and (u.hireDate is null or u.hireDate <= :date)
              and (:allDepartments = true or d.departmentId in :departmentIds)
              and (:departmentId is null or d.departmentId = :departmentId)
              and (:name = '' or locate(lower(:name), lower(u.userName)) > 0)
            order by u.userName asc, u.userId asc
            """)
    Page<User> findAttendanceMembers(
            @Param("status") UserStatus status,
            @Param("date") LocalDate date,
            @Param("allDepartments") boolean allDepartments,
            @Param("departmentIds") Collection<Long> departmentIds,
            @Param("departmentId") Long departmentId,
            @Param("name") String name,
            Pageable pageable
    );

    Optional<User> findByLoginId(String loginId);

    boolean existsByLoginId(String loginId);

    List<User> findAllByDepartmentIsNull();

    List<User> findAllByPositionIsNull();

    @EntityGraph(attributePaths = {"department", "position"})
    Page<User> findAllByDepartmentIsNullOrPositionIsNullOrderByCreatedAtDescUserIdDesc(Pageable pageable);

    @EntityGraph(attributePaths = {"department", "position"})
    Page<User> findAllByOrderByCreatedAtDescUserIdDesc(Pageable pageable);

    @EntityGraph(attributePaths = {"department", "position"})
    Page<User> findAllByStatusAndLoginIdNotOrderByUserNameAscUserIdAsc(UserStatus status, String loginId, Pageable pageable);

    @EntityGraph(attributePaths = {"department", "position"})
    Optional<User> findProfileByLoginId(String loginId);

    boolean existsByDepartment_DepartmentId(Long departmentId);

    boolean existsByPosition_PositionId(Long positionId);
}
