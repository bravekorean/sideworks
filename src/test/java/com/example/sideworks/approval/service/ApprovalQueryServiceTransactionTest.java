package com.example.sideworks.approval.service;

import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

// 조회 서비스를 쓰기 서비스에서 분리하면서 트랜잭션 속성이 빠지지 않았는지 고정한다.
class ApprovalQueryServiceTransactionTest {

    @Test
    void 조회_서비스는_읽기_전용_트랜잭션에서_실행된다() {
        Transactional tx = AnnotatedElementUtils.findMergedAnnotation(ApprovalQueryService.class, Transactional.class);

        assertThat(tx).isNotNull();
        assertThat(tx.readOnly()).isTrue();
    }

    // 최근 활동은 최신 이력 ID 조회와 접근 판정을 두 문장으로 나눠 실행하므로 같은 스냅샷이 필요하다.
    @Test
    void 대시보드와_최근_활동은_REPEATABLE_READ_스냅샷에서_조회한다() throws NoSuchMethodException {
        assertRepeatableReadOnly(ApprovalQueryService.class.getMethod("getDashboard", String.class));
        assertRepeatableReadOnly(ApprovalQueryService.class.getMethod("getRecentActivities", String.class, Pageable.class));
    }

    private static void assertRepeatableReadOnly(java.lang.reflect.Method method) {
        Transactional tx = AnnotatedElementUtils.findMergedAnnotation(method, Transactional.class);

        assertThat(tx).as(method.getName()).isNotNull();
        assertThat(tx.readOnly()).as(method.getName()).isTrue();
        assertThat(tx.isolation()).as(method.getName()).isEqualTo(Isolation.REPEATABLE_READ);
    }
}
