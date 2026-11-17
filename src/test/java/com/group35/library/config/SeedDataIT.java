package com.group35.library.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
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
import com.group35.library.service.LibraryProperties;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

/**
 * LIB-59: the shipped demo seed is consistent with the state rules, so demos and screenshots never
 * show an impossible state. Runs the real {@link SeedData} on its own in-memory database (the other
 * ITs use {@code jdbc:h2:mem:library} with the seed off and must not see these rows).
 * Written after the seed change: regression guards, not RED tests (DoD v1.1).
 */
@SpringBootTest
@Transactional
@TestPropertySource(properties = {
        "library.seed=true",
        "library.scheduling.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:seeddata;DB_CLOSE_DELAY=-1"})
class SeedDataIT {

    @Autowired MemberRepository members;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired LoanRepository loans;
    @Autowired ReservationRepository reservations;
    @Autowired LibraryProperties props;
    @Autowired Clock clock;

    @Test
    @DisplayName("LIB-59 AC1: 11 synthetic members, 42 titles, 84 copies, 16 loans, 8 reservations")
    void seedsTheExtendedDataSet() {
        assertThat(members.count()).isEqualTo(11);
        assertThat(items.count()).isEqualTo(42);
        assertThat(copies.count()).isEqualTo(84);
        assertThat(loans.count()).isEqualTo(16);
        assertThat(reservations.count()).isEqualTo(8);
        assertThat(members.findAll()).filteredOn(m -> m.getRole() == Role.LIBRARIAN).hasSize(2);
        assertThat(members.findAll()).filteredOn(m -> !m.isActive()).extracting(Member::getUsername)
                .containsExactly("inactive1");
    }

    @Test
    @DisplayName("LIB-59 AC2: setup-guide walkthrough still works (C-0001..C-0009 AVAILABLE, student1 below limit)")
    void originalSeedIsUnchanged() {
        List<String> original = IntStream.rangeClosed(1, 9).mapToObj(i -> String.format("C-%04d", i)).toList();
        for (String barcode : original) {
            assertThat(copies.findByBarcode(barcode)).as(barcode).get()
                    .extracting(Copy::getState).isEqualTo(CopyState.AVAILABLE);
        }
        assertThat(copies.findByBarcode("C-0001").orElseThrow().getItem().getTitle()).isEqualTo("Clean Code");
        assertThat(members.findAll()).extracting(Member::getUsername)
                .contains("librarian", "student1", "student2", "academic1");
        long student1Active = activeLoans().stream().filter(l -> l.getMember().getUsername().equals("student1")).count();
        assertThat(student1Active).isLessThan(props.limits().student());
    }

    @Test
    @DisplayName("LIB-59 AC3: every ACTIVE loan's copy is LOANED and every LOANED copy has exactly one ACTIVE loan")
    void loansAndCopyStatesAgree() {
        Map<Long, Long> activeByCopy = activeLoans().stream()
                .collect(Collectors.groupingBy(l -> l.getCopy().getId(), Collectors.counting()));
        for (Copy c : copies.findAll()) {
            long active = activeByCopy.getOrDefault(c.getId(), 0L);
            if (c.getState() == CopyState.LOANED) {
                assertThat(active).as(c.getBarcode()).isEqualTo(1);
            } else {
                assertThat(active).as(c.getBarcode() + " " + c.getState()).isZero();
            }
        }
    }

    @Test
    @DisplayName("LIB-59 AC3: READY holds own a RESERVED copy of the same title; WAITING only when no copy is AVAILABLE")
    void reservationsAgreeWithCopies() {
        List<Reservation> all = reservations.findAll();
        List<Reservation> ready = all.stream().filter(r -> r.getStatus() == ReservationStatus.READY).toList();
        assertThat(ready).isNotEmpty();
        for (Reservation r : ready) {
            assertThat(r.getAssignedCopy()).isNotNull();
            assertThat(r.getAssignedCopy().getState()).isEqualTo(CopyState.RESERVED);
            assertThat(r.getAssignedCopy().getItem().getId()).isEqualTo(r.getItem().getId());
            assertThat(r.getHoldUntil()).isAfter(clock.instant());
        }
        long reservedCopies = copies.findAll().stream().filter(c -> c.getState() == CopyState.RESERVED).count();
        assertThat(reservedCopies).isEqualTo(ready.size());

        List<Reservation> waiting = all.stream().filter(r -> r.getStatus() == ReservationStatus.WAITING).toList();
        assertThat(waiting).isNotEmpty();
        for (Reservation r : waiting) {
            assertThat(copies.countByItemIdAndState(r.getItem().getId(), CopyState.AVAILABLE))
                    .as("AVAILABLE copies of " + r.getItem().getTitle()).isZero();
            assertThat(activeLoans()).as("member does not already hold " + r.getItem().getTitle())
                    .noneMatch(l -> l.getMember().getId().equals(r.getMember().getId())
                            && l.getCopy().getItem().getId().equals(r.getItem().getId()));
        }
    }

    @Test
    @DisplayName("LIB-59 AC3: no member is over the BR-03 limit; inactive members hold nothing")
    void limitsRespected() {
        Map<Long, Long> perMember = activeLoans().stream()
                .collect(Collectors.groupingBy(l -> l.getMember().getId(), Collectors.counting()));
        perMember.forEach((id, n) -> {
            Member m = members.findById(id).orElseThrow();
            int limit = m.getCategory() == MemberCategory.STUDENT ? props.limits().student() : props.limits().academic();
            assertThat(n).as(m.getUsername()).isLessThanOrEqualTo(limit);
            assertThat(m.isActive()).as(m.getUsername() + " is active").isTrue();
            assertThat(m.getRole()).isEqualTo(Role.MEMBER);
        });
    }

    @Test
    @DisplayName("LIB-59 AC3: the history covers overdue, withdrawn, returned and closed reservations")
    void historyCoversEveryState() {
        assertThat(activeLoans()).anyMatch(l -> l.isOverdue(clock.instant()))
                .anyMatch(l -> !l.isOverdue(clock.instant()));
        assertThat(loans.findAll()).filteredOn(l -> l.getStatus() == LoanStatus.RETURNED)
                .isNotEmpty().allMatch(l -> l.getReturnedAt() != null);
        assertThat(copies.findAll()).filteredOn(c -> c.getState() == CopyState.WITHDRAWN)
                .isNotEmpty().allMatch(c -> c.getWithdrawalReason() != null);
        assertThat(reservations.findAll()).extracting(Reservation::getStatus)
                .contains(ReservationStatus.CANCELLED, ReservationStatus.EXPIRED, ReservationStatus.FULFILLED);
        for (Loan l : activeLoans()) {
            assertThat(l.getDueAt()).isEqualTo(l.getLoanedAt().plus(java.time.Duration.ofDays(props.loanDays())));
        }
    }

    private List<Loan> activeLoans() {
        return loans.findAll().stream().filter(l -> l.getStatus() == LoanStatus.ACTIVE).toList();
    }
}
