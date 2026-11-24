package com.group35.library;

import static org.assertj.core.api.Assertions.assertThat;

import com.group35.library.domain.Copy;
import com.group35.library.domain.Item;
import com.group35.library.domain.Loan;
import com.group35.library.domain.Member;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.Role;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.service.LibraryProperties;
import com.group35.library.service.LoanService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * LIB-56: the rule values in the shipped {@code application.yml} are checked, not only the {@code @DefaultValue}s
 * (gap from the LIB-51 exercise: {@code library.loan-days: 15} passed CI). Deliberately <b>no</b>
 * {@code @TestPropertySource} and no {@code properties = ...}: the context binds exactly what is shipped.
 * The only test replacement is the {@link Clock}, via a {@code @Primary} bean in a {@code @TestConfiguration}.
 */
@SpringBootTest
class ShippedConfigurationTest {

    static final Instant NOW = Instant.parse("2026-11-02T09:00:00Z");

    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired LibraryProperties props;
    @Autowired LoanService loanService;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;

    @Test
    @DisplayName("LIB-56 AC1: shipped application.yml binds loanDays 14 (BR-04), holdDays 2 (CR-02), limits STUDENT 3 / ACADEMIC 5 (CR-01)")
    void shippedRuleValuesAreBound() {
        assertThat(props.loanDays()).as("library.loan-days").isEqualTo(14);
        assertThat(props.holdDays()).as("library.hold-days").isEqualTo(2);
        assertThat(props.limits().student()).as("library.limits.student").isEqualTo(3);
        assertThat(props.limits().academic()).as("library.limits.academic").isEqualTo(5);
    }

    @Test
    @DisplayName("LIB-56 AC2: with the shipped configuration LoanService.borrow sets dueAt = loanedAt + 14 days")
    void borrowUsesShippedLoanPeriod() {
        Item item = items.save(new Item("9789990005601", "LIB-56 Shipped Config", "Author", "Testing", 2024));
        Copy copy = copies.save(new Copy("LIB56-0001", item));
        Member member = members.save(new Member("lib56-member", "{noop}x", "LIB-56 Member",
                MemberCategory.STUDENT, Role.MEMBER));

        Loan loan = loanService.borrow(copy.getId(), member.getId());

        assertThat(loan.getLoanedAt()).isEqualTo(NOW);
        assertThat(loan.getDueAt()).isEqualTo(NOW.plus(Duration.ofDays(14)));
    }
}
