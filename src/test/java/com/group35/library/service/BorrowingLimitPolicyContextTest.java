package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.group35.library.domain.Member;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.Role;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

/**
 * Review PR-LIB-20 C-01: the application context must contain exactly one {@link BorrowingLimitPolicy},
 * and it must be {@link DefaultBorrowingLimitPolicy} (no conditional fallback bean in production code).
 *
 * <p>CR-01 (LIB-40): the bean resolves the limit per member category from {@code application.yml}
 * ({@code library.limits.student} = 3, {@code library.limits.academic} = 5). {@code LoanService} is not on
 * this branch (LIB-13), so this context test is the integration-level check of CR-01 here.
 */
@SpringBootTest
class BorrowingLimitPolicyContextTest {

    @Autowired
    ApplicationContext context;

    @Autowired
    BorrowingLimitPolicy policy;

    @Test
    @DisplayName("BR-03: exactly one BorrowingLimitPolicy bean, and it is DefaultBorrowingLimitPolicy")
    void exactlyOneBorrowingLimitPolicyBeanOfDefaultClass() {
        Map<String, BorrowingLimitPolicy> beans = context.getBeansOfType(BorrowingLimitPolicy.class);

        assertThat(beans).hasSize(1);
        assertThat(beans.values()).singleElement().isInstanceOf(DefaultBorrowingLimitPolicy.class);
    }

    @Test
    @DisplayName("CR-01: the policy bean resolves STUDENT -> 3 and ACADEMIC -> 5 from application.yml")
    void policyBeanResolvesLimitPerCategoryFromApplicationYml() {
        Member student = new Member("ctx-student", "hash", "Ctx Student", MemberCategory.STUDENT, Role.MEMBER);
        Member academic = new Member("ctx-academic", "hash", "Ctx Academic", MemberCategory.ACADEMIC, Role.MEMBER);

        assertThat(policy.maxActiveLoans(student)).isEqualTo(3);
        assertThat(policy.maxActiveLoans(academic)).isEqualTo(5);
    }
}
