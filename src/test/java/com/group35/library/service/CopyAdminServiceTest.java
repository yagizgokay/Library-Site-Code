package com.group35.library.service;

import static com.group35.library.service.CirculationFixtures.NOW;
import static com.group35.library.service.CirculationFixtures.copy;
import static com.group35.library.service.CirculationFixtures.item;
import static com.group35.library.service.CirculationFixtures.member;
import static com.group35.library.service.CirculationFixtures.waiting;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.InvalidStateTransitionException;
import com.group35.library.domain.Item;
import com.group35.library.domain.LibraryException;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.WithdrawalReason;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** BR-09 (SRS SR-11, SR-12): withdraw only AVAILABLE copies, with a reason; cancel waiters of a gone title. */
@ExtendWith(MockitoExtension.class)
class CopyAdminServiceTest {

    @Mock CopyRepository copies;
    @Mock ReservationRepository reservations;
    @Mock ItemQueueLock queueLock;

    CopyAdminService service;
    final Item item = item(7);

    @BeforeEach
    void setUp() {
        service = new CopyAdminService(copies, reservations, queueLock);
    }

    private Copy stored(long id, CopyState state) {
        Copy c = copy(id, item, state);
        when(copies.findById(id)).thenReturn(Optional.of(c));
        return c;
    }

    private void nonWithdrawnCopiesLeftAfterwards(long count) {
        when(copies.countByItemIdAndStateNot(item.getId(), CopyState.WITHDRAWN)).thenReturn(count);
    }

    @ParameterizedTest(name = "reason {0}")
    @EnumSource(WithdrawalReason.class)
    @DisplayName("BR-09: an AVAILABLE copy becomes WITHDRAWN and stores the reason")
    void availableCopyIsWithdrawnWithReason(WithdrawalReason reason) {
        Copy c = stored(1, CopyState.AVAILABLE);
        nonWithdrawnCopiesLeftAfterwards(1);

        Copy result = service.withdraw(1, reason);

        assertThat(c.getState()).isEqualTo(CopyState.WITHDRAWN);
        assertThat(c.getWithdrawalReason()).isEqualTo(reason);
        assertThat(result).isSameAs(c);
        verify(copies).save(c);
    }

    @Test
    @DisplayName("BR-09: withdrawing a LOANED copy is rejected and nothing changes")
    void loanedCopyCannotBeWithdrawn() {
        Copy c = stored(1, CopyState.LOANED);

        assertThatThrownBy(() -> service.withdraw(1, WithdrawalReason.LOST))
                .isInstanceOf(InvalidStateTransitionException.class)
                .hasMessageContaining("LOANED");
        assertThat(c.getState()).isEqualTo(CopyState.LOANED);
        assertThat(c.getWithdrawalReason()).isNull();
        verify(copies, never()).save(any());
        verify(reservations, never()).save(any());
    }

    @Test
    @DisplayName("BR-09: withdrawing a RESERVED copy (on the hold shelf) is rejected and nothing changes")
    void reservedCopyCannotBeWithdrawn() {
        Copy c = stored(1, CopyState.RESERVED);

        assertThatThrownBy(() -> service.withdraw(1, WithdrawalReason.DAMAGED))
                .isInstanceOf(InvalidStateTransitionException.class)
                .hasMessageContaining("RESERVED");
        assertThat(c.getState()).isEqualTo(CopyState.RESERVED);
        assertThat(c.getWithdrawalReason()).isNull();
        verify(copies, never()).save(any());
        verify(reservations, never()).save(any());
    }

    @Test
    @DisplayName("BR-09: withdrawing an already WITHDRAWN copy is rejected and keeps the original reason")
    void withdrawnCopyCannotBeWithdrawnAgain() {
        Copy c = stored(1, CopyState.WITHDRAWN);
        c.setWithdrawalReason(WithdrawalReason.LOST);

        assertThatThrownBy(() -> service.withdraw(1, WithdrawalReason.OUTDATED))
                .isInstanceOf(InvalidStateTransitionException.class)
                .hasMessageContaining("WITHDRAWN");
        assertThat(c.getState()).isEqualTo(CopyState.WITHDRAWN);
        assertThat(c.getWithdrawalReason()).isEqualTo(WithdrawalReason.LOST);
        verify(copies, never()).save(any());
        verify(reservations, never()).save(any());
    }

    @Test
    @DisplayName("BR-09: a withdrawal without a reason is rejected and nothing changes")
    void withdrawalWithoutReasonIsRejected() {
        Copy c = copy(1, item, CopyState.AVAILABLE);

        assertThatThrownBy(() -> service.withdraw(1, null))
                .isInstanceOf(LibraryException.class)
                .hasMessageContaining("reason");
        assertThat(c.getState()).isEqualTo(CopyState.AVAILABLE);
        verify(copies, never()).save(any());
    }

    @Test
    @DisplayName("Withdrawing an unknown copy id is NotFound")
    void unknownCopyIsNotFound() {
        when(copies.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.withdraw(99, WithdrawalReason.OTHER))
                .isInstanceOf(NotFoundException.class);
        verify(copies, never()).save(any());
    }

    @Test
    @DisplayName("BR-09 / SR-12: last non-withdrawn copy gone -> every WAITING reservation CANCELLED, reason 'title withdrawn'")
    void lastCopyWithdrawnCancelsWaitingReservations() {
        Copy c = stored(1, CopyState.AVAILABLE);
        nonWithdrawnCopiesLeftAfterwards(0);
        Reservation r1 = waiting(11, item, member(21), NOW.minus(Duration.ofDays(3)));
        Reservation r2 = waiting(12, item, member(22), NOW.minus(Duration.ofDays(1)));
        when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(item.getId(), ReservationStatus.WAITING))
                .thenReturn(List.of(r1, r2));

        service.withdraw(1, WithdrawalReason.LOST);

        assertThat(c.getState()).isEqualTo(CopyState.WITHDRAWN);
        assertThat(List.of(r1, r2)).allSatisfy(r -> {
            assertThat(r.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
            assertThat(r.getCancelReason()).isEqualTo("title withdrawn");
        });
        verify(reservations).save(r1);
        verify(reservations).save(r2);
    }

    @Test
    @DisplayName("BR-09 / SR-12: another non-withdrawn copy remains -> WAITING reservations are kept")
    void otherCopyRemainingKeepsWaitingReservations() {
        Copy c = stored(1, CopyState.AVAILABLE);
        nonWithdrawnCopiesLeftAfterwards(1);

        service.withdraw(1, WithdrawalReason.DAMAGED);

        assertThat(c.getState()).isEqualTo(CopyState.WITHDRAWN);
        verify(reservations, never()).findByItemIdAndStatusOrderByCreatedAtAscIdAsc(any(), any());
        verify(reservations, never()).save(any());
    }

    // ---- LIB-32b circulation desk: withdraw by barcode (UR-07) ----------------------------------

    @Test
    @DisplayName("LIB-32b desk: withdraw by barcode stores the reason (SR-11)")
    void withdrawByBarcodeStoresReason() {
        Copy c = stored(1, CopyState.AVAILABLE);
        when(copies.findByBarcode("C-1")).thenReturn(Optional.of(c));
        nonWithdrawnCopiesLeftAfterwards(1);

        Copy result = service.withdrawByBarcode(" C-1 ", WithdrawalReason.LOST);

        assertThat(result.getState()).isEqualTo(CopyState.WITHDRAWN);
        assertThat(result.getWithdrawalReason()).isEqualTo(WithdrawalReason.LOST);
    }

    @Test
    @DisplayName("LIB-32b desk: withdraw by unknown barcode -> 'No copy with barcode X.'")
    void withdrawByUnknownBarcodeIsNotFound() {
        when(copies.findByBarcode("C-404")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.withdrawByBarcode("C-404", WithdrawalReason.LOST))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("No copy with barcode C-404.");
    }

    @Test
    @DisplayName("LIB-32b desk / BR-09: withdraw by barcode without a reason is rejected, nothing changes")
    void withdrawByBarcodeWithoutReasonIsRejected() {
        Copy c = copy(1, item, CopyState.AVAILABLE);
        org.mockito.Mockito.lenient().when(copies.findByBarcode("C-1")).thenReturn(Optional.of(c));

        assertThatThrownBy(() -> service.withdrawByBarcode("C-1", null))
                .isInstanceOf(LibraryException.class)
                .hasMessage("A withdrawal reason is required (LOST, DAMAGED, OUTDATED or OTHER).");
        assertThat(c.getState()).isEqualTo(CopyState.AVAILABLE);
        verify(copies, never()).save(any());
    }

    // ---- review PR-LIB-31 C-01 / SR-20: withdrawal is a queue operation and takes the Item lock first ----

    @Test
    @DisplayName("BR-08 / SR-20: withdraw locks the item (lockFor copy) before it changes or counts copies and reads the queue")
    void withdrawLocksItemBeforeReadingCopies() {
        Copy c = stored(1, CopyState.AVAILABLE);
        nonWithdrawnCopiesLeftAfterwards(0);
        when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(item.getId(), ReservationStatus.WAITING))
                .thenReturn(List.of());

        service.withdraw(1, WithdrawalReason.LOST);

        InOrder order = inOrder(copies, queueLock, reservations);
        order.verify(copies).findById(1L);
        order.verify(queueLock).lockFor(c);
        order.verify(copies).save(c);
        order.verify(copies).countByItemIdAndStateNot(item.getId(), CopyState.WITHDRAWN);
        order.verify(reservations).findByItemIdAndStatusOrderByCreatedAtAscIdAsc(item.getId(), ReservationStatus.WAITING);
    }

    @Test
    @DisplayName("BR-08 / SR-20: withdraw checks the copy state as re-read under the lock (copy lent meanwhile)")
    void withdrawUsesCopyStateReadUnderTheLock() {
        Copy c = stored(1, CopyState.AVAILABLE);
        // the re-read under the lock shows that another desk lent the copy meanwhile
        doAnswer(inv -> { c.setState(CopyState.LOANED); return null; }).when(queueLock).lockFor(c);

        assertThatThrownBy(() -> service.withdraw(1, WithdrawalReason.DAMAGED))
                .isInstanceOf(InvalidStateTransitionException.class)
                .hasMessageContaining("LOANED");
        assertThat(c.getWithdrawalReason()).isNull();
        verify(copies, never()).save(any());
        verify(reservations, never()).save(any());
    }
}
