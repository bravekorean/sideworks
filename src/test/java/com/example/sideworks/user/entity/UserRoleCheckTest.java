package com.example.sideworks.user.entity;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;

class UserRoleCheckTest {

    // 상태와 무관하게 역할만 본다. 활성 계정 검사가 필요한 곳은 호출부에서 상태를 함께 확인한다.
    @ParameterizedTest
    @EnumSource(UserRole.class)
    void 시스템_관리자_여부는_역할로만_판단한다(UserRole role) {
        User user = User.create("role-check", "encoded", "역할확인", null, null, "E-1",
                null, null, null, null, role, UserStatus.INACTIVE);

        assertThat(user.isSuperAdmin()).isEqualTo(role == UserRole.SUPER_ADMIN);
    }
}
