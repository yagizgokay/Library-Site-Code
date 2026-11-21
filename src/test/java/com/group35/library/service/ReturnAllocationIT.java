package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;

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

/** BR-05 end to end: real Spring context, Flyway schema on H2, real repositories and transactions. */
@SpringBootTest
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false"})
class ReturnAllocationIT {

    static final Instant NOW = Instant.parse("2026-11-02T09:00:00Z");

    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired ReturnService returnService;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;
    @Autowired LoanRepository loans;
    @Autowired ReservationRepository reservations;

    private Member member(String username, boolean active) {
        return member(username, active, MemberCategory.STUDENT);
    }

    private Member member(String username, boolean active, MemberCategory category) {
        Member m = new Member(username, "{noop}x", username, category, Role.MEMBER);
        m.setActive(active);
        return members.save(m);
    }

    @Test
    @DisplayName("BR-05 IT: return persists RETURNED loan, RESERVED copy and READY hold for the oldest eligible waiter")
    void returnAllocatesToOldestEligibleWaiterInDatabase() {
        Item item = items.save(new Item("9789990000501", "IT Book", "Author", "Testing", 2024));
        Copy copy = new Copy("IT-0501", item);
        copy.setState(CopyState.LOANED);
        copy = copies.save(copy);
        Member borrower = member("it-borrower", true);
        Member inactiveOldest = member("it-inactive", false);
        Member eligible = member("it-eligible", true);
        Member youngest = member("it-youngest", true);
        Loan loan = loans.save(new Loan(copy, borrower, NOW.minus(Duration.ofDays(10)), NOW.plus(Duration.ofDays(4))));
        Reservation skipped = reservations.save(new Reservation(item, inactiveOldest, NOW.minus(Duration.ofDays(5))));
        Reservation winner = reservations.save(new Reservation(item, eligible, NOW.minus(Duration.ofDays(4))));
        Reservation later = reservations.save(new Reservation(item, youngest, NOW.minus(Duration.ofDays(1))));

        returnService.returnCopy(copy.getId());

        Loan storedLoan = loans.findById(loan.getId()).orElseThrow();
        assertThat(storedLoan.getStatus()).isEqualTo(LoanStatus.RETURNED);
        assertThat(storedLoan.getReturnedAt()).isEqualTo(NOW);
        assertThat(copies.findById(copy.getId()).orElseThrow().getState()).isEqualTo(CopyState.RESERVED);

        Reservation storedWinner = reservations.findById(winner.getId()).orElseThrow();
        assertThat(storedWinner.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(storedWinner.getAssignedCopy().getId()).isEqualTo(copy.getId());
        assertThat(storedWinner.getHoldUntil()).isEqualTo(NOW.plus(Duration.ofHours(48))); // CR-02
        assertThat(reservations.findById(skipped.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.WAITING);
        assertThat(reservations.findById(later.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.WAITING);
        assertThat(reservations.findByAssignedCopyIdAndStatus(copy.getId(), ReservationStatus.READY))
                .get().extracting(Reservation::getId).isEqualTo(winner.getId());
    }

    @Test
    @DisplayName("BR-05 / CR-01 IT: an ACADEMIC waiter with 4 active loans is eligible (4 < 5) and gets the copy ahead of a STUDENT")
    void academicWaiterWithFourLoansIsEligibleWithRealPolicy() {
        Item item = items.save(new Item("9789990000502", "IT Book CR-01", "Author", "Testing", 2024));
        Copy copy = new Copy("IT-0502", item);
        copy.setState(CopyState.LOANED);
        copy = copies.save(copy);
        Member borrower = member("it-cr01-borrower", true);
        Member academic = member("it-cr01-academic", true, MemberCategory.ACADEMIC);
        Member student = member("it-cr01-student", true);
        loans.save(new Loan(copy, borrower, NOW.minus(Duration.ofDays(10)), NOW.plus(Duration.ofDays(4))));
        Item other = items.save(new Item("9789990000503", "IT Other CR-01", "Author", "Testing", 2024));
        for (int i = 1; i <= 4; i++) { // the ACADEMIC member already has 4 ACTIVE loans
            Copy lent = new Copy("IT-0503-" + i, other);
            lent.setState(CopyState.LOANED);
            loans.save(new Loan(copies.save(lent), academic, NOW.minus(Duration.ofDays(i)), NOW.plus(Duration.ofDays(14 - i))));
        }
        Reservation first = reservations.save(new Reservation(item, academic, NOW.minus(Duration.ofDays(5))));
        Reservation second = reservations.save(new Reservation(item, student, NOW.minus(Duration.ofDays(4))));

        returnService.returnCopy(copy.getId());

        // with a single limit of 3 (v1.1) the academic would be skipped and the student would get the copy
        Reservation storedFirst = reservations.findById(first.getId()).orElseThrow();
        assertThat(storedFirst.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(storedFirst.getAssignedCopy().getId()).isEqualTo(copy.getId());
        assertThat(reservations.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.WAITING);
    }

    @Test
    @DisplayName("BR-05 / CR-01 IT: a STUDENT waiter with 3 active loans is at the limit (3 >= 3) and is skipped; the next waiter gets the copy")
    void studentWaiterWithThreeLoansIsSkippedWithRealPolicy() {
        Item item = items.save(new Item("9789990000504", "IT Book CR-01 student", "Author", "Testing", 2024));
        Copy copy = new Copy("IT-0504", item);
        copy.setState(CopyState.LOANED);
        copy = copies.save(copy);
        Member borrower = member("it-cr01s-borrower", true);
        Member fullStudent = member("it-cr01s-full", true);
        Member nextStudent = member("it-cr01s-next", true);
        loans.save(new Loan(copy, borrower, NOW.minus(Duration.ofDays(10)), NOW.plus(Duration.ofDays(4))));
        Item other = items.save(new Item("9789990000505", "IT Other CR-01 student", "Author", "Testing", 2024));
        for (int i = 1; i <= 3; i++) { // the oldest STUDENT waiter already has 3 ACTIVE loans
            Copy lent = new Copy("IT-0505-" + i, other);
            lent.setState(CopyState.LOANED);
            loans.save(new Loan(copies.save(lent), fullStudent, NOW.minus(Duration.ofDays(i)), NOW.plus(Duration.ofDays(14 - i))));
        }
        Reservation skipped = reservations.save(new Reservation(item, fullStudent, NOW.minus(Duration.ofDays(5))));
        Reservation winner = reservations.save(new Reservation(item, nextStudent, NOW.minus(Duration.ofDays(4))));

        returnService.returnCopy(copy.getId());

        assertThat(reservations.findById(skipped.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.WAITING);
        Reservation storedWinner = reservations.findById(winner.getId()).orElseThrow();
        assertThat(storedWinner.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(storedWinner.getAssignedCopy().getId()).isEqualTo(copy.getId());
    }
}
