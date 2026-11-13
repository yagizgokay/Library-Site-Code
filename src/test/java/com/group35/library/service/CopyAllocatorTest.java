package com.group35.library.service;

import static com.group35.library.service.CirculationFixtures.CLOCK;
import static com.group35.library.service.CirculationFixtures.HOLD_UNTIL;
import static com.group35.library.service.CirculationFixtures.NOW;
import static com.group35.library.service.CirculationFixtures.PROPS;
import static com.group35.library.service.CirculationFixtures.copy;
import static com.group35.library.service.CirculationFixtures.item;
import static com.group35.library.service.CirculationFixtures.member;
import static com.group35.library.service.CirculationFixtures.waiting;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.Item;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.Member;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.Role;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.mockito.InOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CopyAllocatorTest {

    @Mock ReservationRepository reservations;
    @Mock LoanRepository loans;
    @Mock CopyRepository copies;
    @Mock BorrowingLimitPolicy policy;
    @Mock ItemQueueLock queueLock;

    CopyAllocator allocator;

    Item item = item(1L);
    Copy copy = copy(10L, item, CopyState.RESERVED); // e.g. freed by an expired / cancelled hold

    @BeforeEach
    void setUp() {
        allocator = new CopyAllocator(reservations, loans, copies, policy, PROPS, CLOCK, queueLock);
    }

    private void queue(Reservation... waiting) {
        when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING))
                .thenReturn(List.of(waiting));
    }

    @Test
    @DisplayName("BR-05 allocate with empty queue: copy AVAILABLE and saved, no reservation touched")
    void emptyQueueMakesCopyAvailable() {
        queue();

        allocator.allocate(copy);

        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
        verify(copies).save(copy);
        verify(reservations, never()).save(any());
    }

    @Test
    @DisplayName("BR-05 allocate (CR-02): first eligible waiter becomes READY with the copy and holdUntil = now + 48 h (default hold-days)")
    void eligibleWaiterBecomesReady() {
        Member m = member(1L);
        Reservation r = waiting(51L, item, m, NOW.minus(Duration.ofDays(1)));
        queue(r);
        when(loans.countByMemberIdAndStatus(1L, LoanStatus.ACTIVE)).thenReturn(0L);
        when(policy.maxActiveLoans(m)).thenReturn(3);

        allocator.allocate(copy);

        assertThat(copy.getState()).isEqualTo(CopyState.RESERVED);
        assertThat(r.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(r.getAssignedCopy()).isSameAs(copy);
        assertThat(r.getHoldUntil()).isEqualTo(HOLD_UNTIL);
        verify(reservations).save(r);
        verify(copies).save(copy);
    }

    @Test
    @DisplayName("BR-05 allocate: hold window comes from library.hold-days (non-default 5 days, so a hard-coded 48 h fails)")
    void holdWindowIsConfigurable() {
        // review PR-LIB-41 C-01: the value must differ from the shipped default (2, CR-02), otherwise an
        // allocator that ignores LibraryProperties passes this test
        int nonDefaultHoldDays = 5;
        assertThat(nonDefaultHoldDays).isNotEqualTo(PROPS.holdDays());
        allocator = new CopyAllocator(reservations, loans, copies, policy,
                new LibraryProperties(14, nonDefaultHoldDays, new LibraryProperties.Limits(3, 5)), CLOCK, queueLock);
        Member m = member(1L);
        Reservation r = waiting(51L, item, m, NOW.minus(Duration.ofDays(1)));
        queue(r);
        when(loans.countByMemberIdAndStatus(1L, LoanStatus.ACTIVE)).thenReturn(0L);
        when(policy.maxActiveLoans(m)).thenReturn(3);

        allocator.allocate(copy);

        assertThat(r.getHoldUntil()).isEqualTo(NOW.plus(Duration.ofDays(5)));
    }

    @Test
    @DisplayName("BR-05 allocate: the limit comes from BorrowingLimitPolicy per member (one below limit is eligible)")
    void limitIsAskedFromPolicyPerMember() {
        Member academic = member(1L);
        Reservation r = waiting(51L, item, academic, NOW.minus(Duration.ofDays(1)));
        queue(r);
        when(loans.countByMemberIdAndStatus(1L, LoanStatus.ACTIVE)).thenReturn(4L);
        when(policy.maxActiveLoans(academic)).thenReturn(5);

        allocator.allocate(copy);

        assertThat(r.getStatus()).isEqualTo(ReservationStatus.READY);
    }

    @Test
    @DisplayName("BR-05 allocate: inactive and at-limit waiters are skipped and stay WAITING; copy AVAILABLE")
    void ineligibleWaitersAreSkipped() {
        Member inactive = member(1L, Role.MEMBER, false);
        Member atLimit = member(2L);
        Reservation r1 = waiting(51L, item, inactive, NOW.minus(Duration.ofDays(3)));
        Reservation r2 = waiting(52L, item, atLimit, NOW.minus(Duration.ofDays(2)));
        queue(r1, r2);
        when(loans.countByMemberIdAndStatus(2L, LoanStatus.ACTIVE)).thenReturn(3L);
        when(policy.maxActiveLoans(atLimit)).thenReturn(3);

        allocator.allocate(copy);

        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
        assertThat(r1.getStatus()).isEqualTo(ReservationStatus.WAITING);
        assertThat(r2.getStatus()).isEqualTo(ReservationStatus.WAITING);
        verify(reservations, never()).save(any());
    }

    @Test
    @DisplayName("BR-05 allocate: queue order is (createdAt, id) even if the repository returns another order")
    void queueOrderIsEnforcedInService() {
        Member a = member(1L);
        Member b = member(2L);
        Reservation newer = waiting(51L, item, a, NOW.minus(Duration.ofDays(1)));
        Reservation older = waiting(52L, item, b, NOW.minus(Duration.ofDays(6)));
        queue(newer, older);
        when(loans.countByMemberIdAndStatus(2L, LoanStatus.ACTIVE)).thenReturn(0L);
        when(policy.maxActiveLoans(b)).thenReturn(3);

        allocator.allocate(copy);

        assertThat(older.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(newer.getStatus()).isEqualTo(ReservationStatus.WAITING);
    }

    // ---- LIB-50 fault injection: order faults must fail on an assertion, not only on strict stubbing ----
    // Review PR-LIB-50 C-01: ids run AGAINST createdAt here, so an id-only sorter (F7) fails too, and the
    // stubs accept any member, so a wrong order fails on an assertion, not on Mockito strict stubbing.

    private void everyWaiterEligible() {
        when(loans.countByMemberIdAndStatus(anyLong(), eq(LoanStatus.ACTIVE))).thenReturn(0L);
        when(policy.maxActiveLoans(any())).thenReturn(3);
    }

    @Test
    @DisplayName("BR-05 allocate: with every waiter eligible, the oldest createdAt gets the copy even when it has the highest id")
    void oldestWaiterWinsWhenEveryWaiterIsEligible() {
        Reservation newestLowId = waiting(51L, item, member(1L), NOW.minus(Duration.ofDays(1)));
        Reservation middle = waiting(52L, item, member(2L), NOW.minus(Duration.ofDays(3)));
        Reservation oldestHighId = waiting(54L, item, member(4L), NOW.minus(Duration.ofDays(6)));
        queue(newestLowId, middle, oldestHighId); // repository order = id order, deliberately not createdAt order
        everyWaiterEligible();

        allocator.allocate(copy);

        assertThat(oldestHighId.getStatus()).as("oldest createdAt (id 54, day -6)").isEqualTo(ReservationStatus.READY);
        assertThat(oldestHighId.getAssignedCopy()).isSameAs(copy);
        assertThat(middle.getStatus()).as("id 52, day -3").isEqualTo(ReservationStatus.WAITING);
        assertThat(newestLowId.getStatus()).as("lowest id but newest (id 51, day -1)").isEqualTo(ReservationStatus.WAITING);
    }

    @Test
    @DisplayName("BR-05 allocate: with every waiter eligible, a createdAt tie is broken by the lower id")
    void createdAtTieIsBrokenByLowerIdWhenEveryWaiterIsEligible() {
        Instant oldest = NOW.minus(Duration.ofDays(5));
        Reservation newest = waiting(51L, item, member(1L), NOW.minus(Duration.ofDays(1)));
        Reservation tieHigherId = waiting(53L, item, member(3L), oldest);
        Reservation tieLowerId = waiting(52L, item, member(2L), oldest);
        queue(newest, tieHigherId, tieLowerId); // within the tie, the higher id comes first
        everyWaiterEligible();

        allocator.allocate(copy);

        assertThat(tieLowerId.getStatus()).as("same createdAt, lower id (52)").isEqualTo(ReservationStatus.READY);
        assertThat(tieLowerId.getAssignedCopy()).isSameAs(copy);
        assertThat(tieHigherId.getStatus()).as("same createdAt, higher id (53)").isEqualTo(ReservationStatus.WAITING);
        assertThat(newest.getStatus()).as("lowest id but newest (id 51)").isEqualTo(ReservationStatus.WAITING);
    }

    // ---- review PR-LIB-24 C-02 (a) ------------------------------------------------------------

    @Test
    @DisplayName("BR-08 allocate locks the item before it reads the WAITING queue")
    void allocateLocksItemBeforeReadingQueue() {
        queue();

        allocator.allocate(copy);

        InOrder order = inOrder(queueLock, reservations, copies);
        order.verify(queueLock).lock(1L);
        order.verify(reservations).findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING);
        order.verify(copies).save(copy);
    }
}
