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
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.Role;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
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
import org.springframework.test.context.TestPropertySource;

/**
 * CR-01 / LIB-40 AC1-AC2 at loan level (review PR-LIB-40 M-01, follow-ups F-04 a-c): the real {@link LoanService}
 * with the real {@link DefaultBorrowingLimitPolicy}, the shipped {@code application.yml} limits (no limit property
 * is overridden here) and the Flyway schema on H2. Only the clock is fixed.
 */
@SpringBootTest
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false"})
class BorrowingLimitIT {

    static final Instant NOW = Instant.parse("2026-11-02T09:00:00Z");

    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired LoanService loanService;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;
    @Autowired LoanRepository loans;
    @Autowired ReservationRepository reservations;

    private Member member(String username, MemberCategory category) {
        return members.save(new Member(username, "{noop}x", username, category, Role.MEMBER));
    }

    private Copy copy(Item item, String barcode, CopyState state) {
        Copy c = new Copy(barcode, item);
        c.setState(state);
        return copies.save(c);
    }

    /** {@code n} ACTIVE loans for {@code m}, on LOANED copies of a separate item. */
    private void activeLoans(Member m, String prefix, int n) {
        Item other = items.save(new Item("97899900" + prefix + "9", "Other " + prefix, "Author", "Testing", 2024));
        for (int i = 1; i <= n; i++) {
            loans.save(new Loan(copy(other, prefix + "-L" + i, CopyState.LOANED), m,
                    NOW.minus(Duration.ofDays(i)), NOW.plus(Duration.ofDays(14 - i))));
        }
    }

    private long active(Member m) {
        return loans.countByMemberIdAndStatus(m.getId(), LoanStatus.ACTIVE);
    }

    @Test
    @DisplayName("CR-01 AC1: STUDENT with 2 loans borrows a 3rd; the 4th is rejected 'Member already has 3 items on loan (limit 3).'")
    void studentBoundaryTwoToThreeAllowedThreeToFourRejected() {
        Member student = member("cr01-student", MemberCategory.STUDENT);
        activeLoans(student, "0601", 2);
        Item item = items.save(new Item("9789990000601", "CR-01 Student", "Author", "Testing", 2024));
        Copy third = copy(item, "IT-0601-A", CopyState.AVAILABLE);
        Copy fourth = copy(item, "IT-0601-B", CopyState.AVAILABLE);

        loanService.borrow(third.getId(), student.getId());
        assertThat(active(student)).isEqualTo(3);

        assertThatThrownBy(() -> loanService.borrow(fourth.getId(), student.getId()))
                .isInstanceOf(BorrowingLimitExceededException.class)
                .hasMessage("Member already has 3 items on loan (limit 3).");
        assertThat(active(student)).isEqualTo(3);
        assertThat(copies.findById(fourth.getId()).orElseThrow().getState()).isEqualTo(CopyState.AVAILABLE);
    }

    @Test
    @DisplayName("CR-01 AC2: ACADEMIC with 4 loans borrows a 5th; the 6th is rejected 'Member already has 5 items on loan (limit 5).'")
    void academicBoundaryFourToFiveAllowedFiveToSixRejected() {
        Member academic = member("cr01-academic", MemberCategory.ACADEMIC);
        activeLoans(academic, "0602", 4);
        Item item = items.save(new Item("9789990000602", "CR-01 Academic", "Author", "Testing", 2024));
        Copy fifth = copy(item, "IT-0602-A", CopyState.AVAILABLE);
        Copy sixth = copy(item, "IT-0602-B", CopyState.AVAILABLE);

        loanService.borrow(fifth.getId(), academic.getId());
        assertThat(active(academic)).isEqualTo(5);

        assertThatThrownBy(() -> loanService.borrow(sixth.getId(), academic.getId()))
                .isInstanceOf(BorrowingLimitExceededException.class)
                .hasMessage("Member already has 5 items on loan (limit 5).");
        assertThat(active(academic)).isEqualTo(5);
        assertThat(copies.findById(sixth.getId()).orElseThrow().getState()).isEqualTo(CopyState.AVAILABLE);
    }

    @Test
    @DisplayName("CR-01 D2-06: READY holds are not counted; STUDENT with 2 loans + 2 READY holds collects one, the second is rejected and stays READY")
    void readyHoldsAreNotCountedButPickupStillNeedsAFreeSlot() {
        Member student = member("cr01-holds", MemberCategory.STUDENT);
        activeLoans(student, "0603", 2);
        Item a = items.save(new Item("9789990000603", "CR-01 Hold A", "Author", "Testing", 2024));
        Item b = items.save(new Item("9789990000604", "CR-01 Hold B", "Author", "Testing", 2024));
        Copy heldA = copy(a, "IT-0603-A", CopyState.RESERVED);
        Copy heldB = copy(b, "IT-0604-A", CopyState.RESERVED);
        Reservation ra = ready(a, student, heldA);
        Reservation rb = ready(b, student, heldB);

        loanService.borrow(heldA.getId(), student.getId());
        assertThat(active(student)).isEqualTo(3);
        assertThat(reservations.findById(ra.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.FULFILLED);

        assertThatThrownBy(() -> loanService.borrow(heldB.getId(), student.getId()))
                .isInstanceOf(BorrowingLimitExceededException.class)
                .hasMessage("Member already has 3 items on loan (limit 3).");
        assertThat(reservations.findById(rb.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(copies.findById(heldB.getId()).orElseThrow().getState()).isEqualTo(CopyState.RESERVED);
    }

    private Reservation ready(Item item, Member m, Copy held) {
        Reservation r = new Reservation(item, m, NOW.minus(Duration.ofDays(3)));
        r.setStatus(ReservationStatus.READY);
        r.setAssignedCopy(held);
        r.setHoldUntil(NOW.plus(Duration.ofHours(48)));
        return reservations.save(r);
    }
}
