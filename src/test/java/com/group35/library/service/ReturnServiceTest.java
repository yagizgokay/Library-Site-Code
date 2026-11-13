package com.group35.library.service;

import static com.group35.library.service.CirculationFixtures.CLOCK;
import static com.group35.library.service.CirculationFixtures.HOLD_UNTIL;
import static com.group35.library.service.CirculationFixtures.NOW;
import static com.group35.library.service.CirculationFixtures.PROPS;
import static com.group35.library.service.CirculationFixtures.activeLoan;
import static com.group35.library.service.CirculationFixtures.copy;
import static com.group35.library.service.CirculationFixtures.item;
import static com.group35.library.service.CirculationFixtures.member;
import static com.group35.library.service.CirculationFixtures.waiting;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.doAnswer;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.InvalidStateTransitionException;
import com.group35.library.domain.Item;
import com.group35.library.domain.Loan;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.Member;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.Role;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.mockito.InOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ReturnServiceTest {

    @Mock CopyRepository copies;
    @Mock LoanRepository loans;
    @Mock ReservationRepository reservations;
    @Mock BorrowingLimitPolicy policy;
    @Mock ItemQueueLock queueLock;

    ReturnService service;

    Item item = item(1L);
    Copy copy = copy(10L, item, CopyState.LOANED);
    Member borrower = member(100L);
    Loan loan = activeLoan(1000L, copy, borrower);

    @BeforeEach
    void setUp() {
        // real allocator over the same mocks: these behavioural tests are unchanged by the LIB-20 refactor
        CopyAllocator allocator = new CopyAllocator(reservations, loans, copies, policy, PROPS, CLOCK, queueLock);
        service = new ReturnService(copies, loans, allocator, CLOCK, queueLock);
    }

    private void copyIsOnLoan() {
        when(copies.findById(10L)).thenReturn(Optional.of(copy));
        when(loans.findByCopyIdAndStatus(10L, LoanStatus.ACTIVE)).thenReturn(Optional.of(loan));
    }

    private void queue(Reservation... waiting) {
        when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING))
                .thenReturn(List.of(waiting));
    }

    private void activeLoans(Member m, long count) {
        when(loans.countByMemberIdAndStatus(m.getId(), LoanStatus.ACTIVE)).thenReturn(count);
    }

    @Test
    @DisplayName("BR-05 return marks the loan RETURNED with returnedAt = now")
    void returnMarksLoanReturned() {
        copyIsOnLoan();
        queue();

        Loan result = service.returnCopy(10L);

        assertThat(result).isSameAs(loan);
        assertThat(loan.getStatus()).isEqualTo(LoanStatus.RETURNED);
        assertThat(loan.getReturnedAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("BR-05 return without waiting reservations makes the copy AVAILABLE")
    void returnWithoutWaitersMakesCopyAvailable() {
        copyIsOnLoan();
        queue();

        service.returnCopy(10L);

        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
    }

    @Test
    @DisplayName("BR-05 returned copy goes to the oldest WAITING reservation (CR-02): READY, assigned, holdUntil = now + 48 h (default hold-days)")
    void returnAssignsCopyToOldestWaiter() {
        Member first = member(1L);
        Member second = member(2L);
        Reservation oldest = waiting(51L, item, first, NOW.minus(Duration.ofDays(4)));
        Reservation newer = waiting(52L, item, second, NOW.minus(Duration.ofDays(1)));
        copyIsOnLoan();
        queue(oldest, newer);
        activeLoans(first, 0);
        when(policy.maxActiveLoans(first)).thenReturn(3);

        service.returnCopy(10L);

        assertThat(copy.getState()).isEqualTo(CopyState.RESERVED);
        assertThat(oldest.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(oldest.getAssignedCopy()).isSameAs(copy);
        assertThat(oldest.getHoldUntil()).isEqualTo(HOLD_UNTIL);
        assertThat(newer.getStatus()).isEqualTo(ReservationStatus.WAITING);
        assertThat(newer.getAssignedCopy()).isNull();
        assertThat(loan.getStatus()).isEqualTo(LoanStatus.RETURNED);
    }

    @Test
    @DisplayName("BR-05 equal createdAt: the reservation with the lower id wins")
    void tieOnCreatedAtIsBrokenById() {
        Member a = member(1L);
        Member b = member(2L);
        Reservation higherId = waiting(58L, item, a, NOW.minus(Duration.ofDays(2)));
        Reservation lowerId = waiting(55L, item, b, NOW.minus(Duration.ofDays(2)));
        copyIsOnLoan();
        queue(higherId, lowerId);
        activeLoans(b, 0);
        when(policy.maxActiveLoans(b)).thenReturn(3);

        service.returnCopy(10L);

        assertThat(lowerId.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(higherId.getStatus()).isEqualTo(ReservationStatus.WAITING);
    }

    @Test
    @DisplayName("BR-05 inactive member is skipped but stays WAITING; next eligible member gets the copy")
    void inactiveWaiterIsSkipped() {
        Member inactive = member(1L, Role.MEMBER, false);
        Member eligible = member(2L);
        Reservation skipped = waiting(51L, item, inactive, NOW.minus(Duration.ofDays(4)));
        Reservation winner = waiting(52L, item, eligible, NOW.minus(Duration.ofDays(1)));
        copyIsOnLoan();
        queue(skipped, winner);
        activeLoans(eligible, 0);
        when(policy.maxActiveLoans(eligible)).thenReturn(3);

        service.returnCopy(10L);

        assertThat(skipped.getStatus()).isEqualTo(ReservationStatus.WAITING);
        assertThat(skipped.getAssignedCopy()).isNull();
        assertThat(winner.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(winner.getAssignedCopy()).isSameAs(copy);
    }

    @Test
    @DisplayName("BR-05 boundary: member exactly at the borrowing limit is skipped, member one below is eligible")
    void memberAtLimitIsSkippedMemberBelowLimitIsEligible() {
        Member atLimit = member(1L);
        Member belowLimit = member(2L);
        Reservation skipped = waiting(51L, item, atLimit, NOW.minus(Duration.ofDays(4)));
        Reservation winner = waiting(52L, item, belowLimit, NOW.minus(Duration.ofDays(1)));
        copyIsOnLoan();
        queue(skipped, winner);
        activeLoans(atLimit, 3);
        activeLoans(belowLimit, 2);
        when(policy.maxActiveLoans(any())).thenReturn(3);

        service.returnCopy(10L);

        assertThat(skipped.getStatus()).isEqualTo(ReservationStatus.WAITING);
        assertThat(winner.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(copy.getState()).isEqualTo(CopyState.RESERVED);
    }

    @Test
    @DisplayName("BR-05 no eligible waiter: copy AVAILABLE and every reservation stays WAITING")
    void noEligibleWaiterMakesCopyAvailable() {
        Member inactive = member(1L, Role.MEMBER, false);
        Member atLimit = member(2L);
        Reservation r1 = waiting(51L, item, inactive, NOW.minus(Duration.ofDays(4)));
        Reservation r2 = waiting(52L, item, atLimit, NOW.minus(Duration.ofDays(1)));
        copyIsOnLoan();
        queue(r1, r2);
        activeLoans(atLimit, 3);
        when(policy.maxActiveLoans(atLimit)).thenReturn(3);

        service.returnCopy(10L);

        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
        assertThat(r1.getStatus()).isEqualTo(ReservationStatus.WAITING);
        assertThat(r2.getStatus()).isEqualTo(ReservationStatus.WAITING);
        assertThat(r2.getHoldUntil()).isNull();
    }

    @Test
    @DisplayName("BR-11 returnOfNonLoanedCopyIsRejected: AVAILABLE copy cannot be returned, nothing changes")
    void returnOfNonLoanedCopyIsRejected() {
        Copy available = copy(11L, item, CopyState.AVAILABLE);
        when(copies.findById(11L)).thenReturn(Optional.of(available));

        assertThatThrownBy(() -> service.returnCopy(11L))
                .isInstanceOf(InvalidStateTransitionException.class)
                .hasMessageContaining("not on loan");

        assertThat(available.getState()).isEqualTo(CopyState.AVAILABLE);
        verify(copies, never()).save(any());
        verify(loans, never()).save(any());
        verifyNoInteractions(reservations);
    }

    @Test
    @DisplayName("BR-11 RESERVED copy (on hold, not loaned) cannot be returned")
    void returnOfReservedCopyIsRejected() {
        Copy reserved = copy(12L, item, CopyState.RESERVED);
        when(copies.findById(12L)).thenReturn(Optional.of(reserved));

        assertThatThrownBy(() -> service.returnCopy(12L))
                .isInstanceOf(InvalidStateTransitionException.class)
                .hasMessageContaining("not on loan");

        assertThat(reserved.getState()).isEqualTo(CopyState.RESERVED);
        verify(copies, never()).save(any());
        verify(loans, never()).save(any());
        verifyNoInteractions(reservations);
    }

    @Test
    @DisplayName("BR-11 copy flagged LOANED but without an ACTIVE loan record is rejected, nothing changes")
    void loanedCopyWithoutActiveLoanIsRejected() {
        when(copies.findById(10L)).thenReturn(Optional.of(copy));
        when(loans.findByCopyIdAndStatus(10L, LoanStatus.ACTIVE)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.returnCopy(10L))
                .isInstanceOf(InvalidStateTransitionException.class)
                .hasMessageContaining("no active loan record");

        assertThat(copy.getState()).isEqualTo(CopyState.LOANED);
        verify(copies, never()).save(any());
        verify(loans, never()).save(any());
        verifyNoInteractions(reservations);
    }

    @Test
    @DisplayName("BR-11 invalid input: unknown copy id -> NotFoundException")
    void unknownCopyIsNotFound() {
        when(copies.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.returnCopy(999L))
                .isInstanceOf(NotFoundException.class);
    }

    // ---- review PR-LIB-24 C-02 (a): the item lock is taken before any queue/copy state is read ----

    @Test
    @DisplayName("BR-08 returnCopy locks the item (lockFor copy) before it reads the loan or the queue")
    void returnLocksItemBeforeReadingState() {
        copyIsOnLoan();
        queue();

        service.returnCopy(10L);

        InOrder order = inOrder(queueLock, loans, reservations);
        order.verify(queueLock).lockFor(copy);
        order.verify(loans).findByCopyIdAndStatus(10L, LoanStatus.ACTIVE);
        order.verify(reservations).findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING);
    }

    @Test
    @DisplayName("BR-08 returnCopy checks the copy state as re-read under the lock (concurrent return already done)")
    void returnUsesCopyStateReadUnderTheLock() {
        when(copies.findById(10L)).thenReturn(Optional.of(copy));
        // the re-read under the lock shows that another desk returned the copy meanwhile
        doAnswer(inv -> { copy.setState(CopyState.AVAILABLE); return null; }).when(queueLock).lockFor(copy);

        assertThatThrownBy(() -> service.returnCopy(10L))
                .isInstanceOf(InvalidStateTransitionException.class);
        verify(loans, never()).findByCopyIdAndStatus(any(), any());
        verify(copies, never()).save(any());
        verifyNoInteractions(reservations);
    }

    // ---- LIB-32b circulation desk: return by barcode (SRS §7.2) ---------------------------------

    @Test
    @DisplayName("LIB-32b desk: return by barcode marks the loan RETURNED and allocates (BR-05)")
    void returnByBarcodeReturnsTheLoan() {
        when(copies.findByBarcode("C-10")).thenReturn(Optional.of(copy));
        when(copies.findById(10L)).thenReturn(Optional.of(copy));
        when(loans.findByCopyIdAndStatus(10L, LoanStatus.ACTIVE)).thenReturn(Optional.of(loan));
        queue();

        Loan result = service.returnByBarcode(" C-10 ");

        assertThat(result.getStatus()).isEqualTo(LoanStatus.RETURNED);
        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
    }

    @Test
    @DisplayName("LIB-32b desk: unknown barcode -> 'No copy with barcode X.' (SRS §7.2)")
    void returnByUnknownBarcodeIsNotFound() {
        when(copies.findByBarcode("C-404")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.returnByBarcode("C-404"))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("No copy with barcode C-404.");
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("LIB-32b desk / BR-11: copy not on loan -> exact SRS §7.2 sentence, nothing changes")
    void returnByBarcodeNotOnLoanUsesSrsMessage() {
        Copy available = copy(11L, item, CopyState.AVAILABLE);
        when(copies.findByBarcode("C-11")).thenReturn(Optional.of(available));
        when(copies.findById(11L)).thenReturn(Optional.of(available));

        assertThatThrownBy(() -> service.returnByBarcode("C-11"))
                .isInstanceOf(InvalidStateTransitionException.class)
                .hasMessage("This copy is not on loan and cannot be returned.");
        assertThat(available.getState()).isEqualTo(CopyState.AVAILABLE);
        verify(loans, never()).save(any());
    }
}
