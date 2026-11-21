package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.group35.library.domain.BorrowingLimitExceededException;
import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.Item;
import com.group35.library.domain.Loan;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.Member;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.Role;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

/**
 * CR-01 D2-03 (review PR-LIB-40 F-04 d): when the Board lowers a limit, members above it keep their loans;
 * only new loans are refused. Here {@code library.limits.academic} is lowered to 4 on purpose.
 */
@SpringBootTest
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false",
        "library.limits.academic=4"})
class LoweredLimitIT {

    @Autowired LoanService loanService;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;
    @Autowired LoanRepository loans;

    @Test
    @DisplayName("CR-01 D2-03: ACADEMIC with 5 loans and limits.academic = 4 keeps all 5; the next loan is rejected '(limit 4)'")
    void loweredLimitKeepsExistingLoansAndRejectsTheNextOne() {
        Instant now = Instant.now();
        Member academic = members.save(new Member("cr01-lowered", "{noop}x", "cr01-lowered",
                MemberCategory.ACADEMIC, Role.MEMBER));
        Item other = items.save(new Item("9789990000701", "CR-01 Lowered", "Author", "Testing", 2024));
        for (int i = 1; i <= 5; i++) {
            Copy lent = new Copy("IT-0701-L" + i, other);
            lent.setState(CopyState.LOANED);
            loans.save(new Loan(copies.save(lent), academic, now.minus(Duration.ofDays(i)), now.plus(Duration.ofDays(14 - i))));
        }
        Copy next = copies.save(new Copy("IT-0701-A", other));

        assertThatThrownBy(() -> loanService.borrow(next.getId(), academic.getId()))
                .isInstanceOf(BorrowingLimitExceededException.class)
                .hasMessage("Member already has 5 items on loan (limit 4).");
        assertThat(loans.countByMemberIdAndStatus(academic.getId(), LoanStatus.ACTIVE)).isEqualTo(5);
        assertThat(copies.findById(next.getId()).orElseThrow().getState()).isEqualTo(CopyState.AVAILABLE);
    }
}
