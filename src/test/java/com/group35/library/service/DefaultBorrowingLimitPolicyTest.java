package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.group35.library.domain.Member;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.Role;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * BR-03 after CR-01 (SRS v1.2 SR-03, SR-04; client session 2 D2-01–D2-03): the borrowing limit depends on
 * the member category (STUDENT 3, ACADEMIC 5), configured as {@code library.limits.student} and
 * {@code library.limits.academic}.
 *
 * <p>The v1.1 tests {@code baselineStudentLimitIsDefaultLimitOf3}, {@code baselineAcademicLimitIsSameDefaultLimitOf3}
 * and {@code baselineLimitFollowsDefaultLimitPropertyOverride} asserted one limit for every category
 * ({@code library.default-limit}); that is no longer required behaviour and they were removed
 * (see {@code docs/evidence/requirement-change-CR-01.md}).
 *
 * <p>{@link LibraryProperties} is bound from a property map exactly as Spring binds {@code application.yml},
 * so the tests state the rule through property names, not through the record's constructor.
 */
class DefaultBorrowingLimitPolicyTest {

    private static Member member(MemberCategory category) {
        return new Member("u-" + category, "hash", "User " + category, category, Role.MEMBER);
    }

    private static BorrowingLimitPolicy policyWith(Map<String, String> properties) {
        LibraryProperties props = new Binder(new MapConfigurationPropertySource(properties))
                .bindOrCreate("library", LibraryProperties.class);
        return new DefaultBorrowingLimitPolicy(props);
    }

    @Test
    @DisplayName("CR-01: a STUDENT may hold 3 active loans (2 -> 3 allowed, 3 -> 4 rejected) - regression guard, value unchanged by CR-01")
    void studentLimitIs3() {
        // Regression guard, not a RED driver (review PR-LIB-40 C-02): CR-01 kept the student limit at 3,
        // so this passes before and after the change. Renamed from studentLimitIs3FromCategoryNotFromRetiredDefaultLimit.
        BorrowingLimitPolicy policy = policyWith(Map.of());

        assertThat(policy.maxActiveLoans(member(MemberCategory.STUDENT))).isEqualTo(3);
    }

    @Test
    @DisplayName("CR-01: an ACADEMIC may hold 5 active loans (4 -> 5 allowed, 5 -> 6 rejected)")
    void academicLimitIs5() {
        BorrowingLimitPolicy policy = policyWith(Map.of());

        assertThat(policy.maxActiveLoans(member(MemberCategory.ACADEMIC))).isEqualTo(5);
    }

    @Test
    @DisplayName("CR-01: library.limits.student overrides the STUDENT limit only")
    void studentLimitFollowsLimitsStudentProperty() {
        BorrowingLimitPolicy policy = policyWith(Map.of("library.limits.student", "4"));

        assertThat(policy.maxActiveLoans(member(MemberCategory.STUDENT))).isEqualTo(4);
        assertThat(policy.maxActiveLoans(member(MemberCategory.ACADEMIC))).isEqualTo(5);
    }

    @Test
    @DisplayName("CR-01: library.limits.academic overrides the ACADEMIC limit only")
    void academicLimitFollowsLimitsAcademicProperty() {
        BorrowingLimitPolicy policy = policyWith(Map.of("library.limits.academic", "6"));

        assertThat(policy.maxActiveLoans(member(MemberCategory.ACADEMIC))).isEqualTo(6);
        assertThat(policy.maxActiveLoans(member(MemberCategory.STUDENT))).isEqualTo(3);
    }

    @Test
    @DisplayName("CR-01: library.limits.academic can also be lowered (5 -> 4); D2-03 loan behaviour is tested at loan level (LIB-13 follow-up F-04 d)")
    void academicLimitPropertyCanBeLowered() {
        // Renamed from loweredAcademicLimitIsReported (review PR-LIB-40 C-03): this checks the property only, not D2-03.
        BorrowingLimitPolicy policy = policyWith(Map.of("library.limits.academic", "4"));

        assertThat(policy.maxActiveLoans(member(MemberCategory.ACADEMIC))).isEqualTo(4);
    }
}
