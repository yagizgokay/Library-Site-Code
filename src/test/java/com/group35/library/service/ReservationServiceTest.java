package com.group35.library.service;

import static com.group35.library.service.CirculationFixtures.CLOCK;
import static com.group35.library.service.CirculationFixtures.HOLD_UNTIL;
import static com.group35.library.service.CirculationFixtures.NOW;
import static com.group35.library.service.CirculationFixtures.PROPS;
import static com.group35.library.service.CirculationFixtures.copy;
import static com.group35.library.service.CirculationFixtures.ready;
import static com.group35.library.service.CirculationFixtures.item;
import static com.group35.library.service.CirculationFixtures.librarian;
import static com.group35.library.service.CirculationFixtures.member;
import static com.group35.library.service.CirculationFixtures.waiting;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.InvalidStateTransitionException;
import com.group35.library.domain.Item;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.Member;
import com.group35.library.domain.NotAuthorizedException;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationNotAllowedException;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

@ExtendWith(MockitoExtension.class)
class ReservationServiceTest {

    @Mock ItemRepository items;
    @Mock MemberRepository members;
    @Mock CopyRepository copies;
    @Mock LoanRepository loans;
    @Mock ReservationRepository reservations;
    @Mock BorrowingLimitPolicy policy;
    @Mock ItemQueueLock queueLock;
    @Mock PlatformTransactionManager txManager;

    ReservationService service;

    Item item = item(1L);
    Member member = member(7L);

    @BeforeEach
    void setUp() {
        CopyAllocator allocator = new CopyAllocator(reservations, loans, copies, policy, PROPS, CLOCK, queueLock);
        service = new ReservationService(items, members, copies, loans, reservations, allocator, CLOCK, queueLock,
                txManager);
    }

    @Nested
    class Reserve {

        @BeforeEach
        void itemAndMemberExist() {
            when(items.findByIdForUpdate(1L)).thenReturn(Optional.of(item));
            when(members.findById(7L)).thenReturn(Optional.of(member));
        }

        private void noAvailableCopy() {
            when(copies.countByItemIdAndState(1L, CopyState.AVAILABLE)).thenReturn(0L);
        }

        private void reservableCopies(long count) {
            when(copies.countByItemIdAndStateNot(1L, CopyState.WITHDRAWN)).thenReturn(count);
        }

        private void noLoanOfItem() {
            when(loans.existsByMemberIdAndCopyItemIdAndStatus(7L, 1L, LoanStatus.ACTIVE)).thenReturn(false);
        }

        private void noOpenReservationForItem() {
            when(reservations.existsByItemIdAndMemberIdAndStatusIn(1L, 7L,
                    EnumSet.of(ReservationStatus.WAITING, ReservationStatus.READY))).thenReturn(false);
        }

        private void memberHolds(Reservation... existing) {
            when(reservations.findByMemberIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(existing));
        }

        private void allChecksBeforeLimitPass() {
            noAvailableCopy();
            reservableCopies(2);
            noLoanOfItem();
            noOpenReservationForItem();
        }

        private Reservation[] reservationsOtherItems(int count, ReservationStatus status) {
            List<Reservation> list = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Reservation r = waiting(200L + i, item(100L + i), member, NOW.minus(Duration.ofDays(i + 1)));
                r.setStatus(status);
                list.add(r);
            }
            return list.toArray(Reservation[]::new);
        }

        private Reservation[] concat(Reservation[] a, Reservation[] b) {
            List<Reservation> list = new ArrayList<>(List.of(a));
            list.addAll(List.of(b));
            return list.toArray(Reservation[]::new);
        }

        @Test
        @DisplayName("BR-06 valid: all copies out -> WAITING reservation created at now and saved")
        void createsWaitingReservation() {
            allChecksBeforeLimitPass();
            memberHolds();
            when(reservations.save(any(Reservation.class))).thenAnswer(inv -> inv.getArgument(0));

            Reservation r = service.reserve(1L, 7L);

            assertThat(r).isNotNull();
            assertThat(r.getStatus()).isEqualTo(ReservationStatus.WAITING);
            assertThat(r.getCreatedAt()).isEqualTo(NOW);
            assertThat(r.getItem()).isSameAs(item);
            assertThat(r.getMember()).isSameAs(member);
            assertThat(r.getAssignedCopy()).isNull();
            assertThat(r.getHoldUntil()).isNull();
            verify(reservations).save(r);
        }

        @Test
        @DisplayName("BR-06 rejected: an AVAILABLE copy exists (borrow it instead)")
        void rejectedWhenCopyAvailable() {
            when(copies.countByItemIdAndState(1L, CopyState.AVAILABLE)).thenReturn(1L);

            assertThatThrownBy(() -> service.reserve(1L, 7L))
                    .isInstanceOf(ReservationNotAllowedException.class)
                    .hasMessageContaining("available");
            verify(reservations, never()).save(any());
        }

        @Test
        @DisplayName("BR-06 rejected: item has no non-WITHDRAWN copy (nothing could ever be allocated)")
        void rejectedWhenAllCopiesWithdrawn() {
            noAvailableCopy();
            reservableCopies(0);

            assertThatThrownBy(() -> service.reserve(1L, 7L))
                    .isInstanceOf(ReservationNotAllowedException.class)
                    .hasMessageContaining("no copies");
            verify(reservations, never()).save(any());
        }

        @Test
        @DisplayName("BR-06 rejected: member already has an ACTIVE loan of this item")
        void cannotReserveItemAlreadyOnLoanToSameMember() {
            noAvailableCopy();
            reservableCopies(1);
            when(loans.existsByMemberIdAndCopyItemIdAndStatus(7L, 1L, LoanStatus.ACTIVE)).thenReturn(true);

            assertThatThrownBy(() -> service.reserve(1L, 7L))
                    .isInstanceOf(ReservationNotAllowedException.class)
                    .hasMessageContaining("on loan");
            verify(reservations, never()).save(any());
        }

        @Test
        @DisplayName("BR-06 rejected: member already has a WAITING or READY reservation for the item")
        void rejectedWhenAlreadyReservedByMember() {
            noAvailableCopy();
            reservableCopies(1);
            noLoanOfItem();
            when(reservations.existsByItemIdAndMemberIdAndStatusIn(1L, 7L,
                    EnumSet.of(ReservationStatus.WAITING, ReservationStatus.READY))).thenReturn(true);

            assertThatThrownBy(() -> service.reserve(1L, 7L))
                    .isInstanceOf(ReservationNotAllowedException.class)
                    .hasMessageContaining("already has a reservation");
            verify(reservations, never()).save(any());
        }

        @Test
        @DisplayName("BR-06 boundary: 5th open reservation is allowed (member holds 4 WAITING/READY)")
        void fifthReservationIsAllowed() {
            allChecksBeforeLimitPass();
            Reservation[] four = concat(reservationsOtherItems(3, ReservationStatus.WAITING),
                    new Reservation[] {readyOtherItem()});
            memberHolds(four);
            when(reservations.save(any(Reservation.class))).thenAnswer(inv -> inv.getArgument(0));

            Reservation r = service.reserve(1L, 7L);

            assertThat(r).isNotNull();
            assertThat(r.getStatus()).isEqualTo(ReservationStatus.WAITING);
        }

        @Test
        @DisplayName("BR-06 boundary: 6th open reservation is rejected (member holds 5 WAITING/READY)")
        void sixthReservationIsRejected() {
            allChecksBeforeLimitPass();
            memberHolds(concat(reservationsOtherItems(4, ReservationStatus.WAITING),
                    new Reservation[] {readyOtherItem()}));

            assertThatThrownBy(() -> service.reserve(1L, 7L))
                    .isInstanceOf(ReservationNotAllowedException.class)
                    .hasMessageContaining("5 open reservations");
            verify(reservations, never()).save(any());
        }

        @Test
        @DisplayName("BR-06 boundary: closed reservations (FULFILLED/CANCELLED/EXPIRED) do not count towards the 5")
        void closedReservationsDoNotCount() {
            allChecksBeforeLimitPass();
            Reservation[] open = reservationsOtherItems(4, ReservationStatus.WAITING);
            Reservation[] closed = concat(concat(
                    reservationsOtherItems(1, ReservationStatus.FULFILLED),
                    reservationsOtherItems(1, ReservationStatus.CANCELLED)),
                    reservationsOtherItems(1, ReservationStatus.EXPIRED));
            memberHolds(concat(open, closed));
            when(reservations.save(any(Reservation.class))).thenAnswer(inv -> inv.getArgument(0));

            assertThat(service.reserve(1L, 7L)).isNotNull();
        }

        private Reservation readyOtherItem() {
            Reservation r = waiting(300L, item(300L), member, NOW.minus(Duration.ofDays(9)));
            r.setStatus(ReservationStatus.READY);
            return r;
        }
    }

    @Nested
    class ExpireHolds {

        Copy heldCopy = copy(10L, item, CopyState.RESERVED);
        Member holder = member(8L);

        private void readyReservations(Reservation... ready) {
            when(reservations.findByStatus(ReservationStatus.READY)).thenReturn(List.of(ready));
            for (Reservation r : ready) { // re-read inside the per-hold transaction (only for expired ones)
                lenient().when(reservations.findById(r.getId())).thenReturn(Optional.of(r));
            }
        }

        private void queue(Reservation... waiting) {
            when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING))
                    .thenReturn(List.of(waiting));
        }

        private void eligible(Member m) {
            when(loans.countByMemberIdAndStatus(m.getId(), LoanStatus.ACTIVE)).thenReturn(0L);
            when(policy.maxActiveLoans(m)).thenReturn(3);
        }

        @Test
        @DisplayName("BR-07 hold past holdUntil -> EXPIRED; copy passed to the next eligible waiter (READY, new holdUntil = now + 48 h, CR-02)")
        void expiredHoldIsPassedToNextWaiter() {
            Reservation expired = ready(60L, item, holder, heldCopy, NOW.minusSeconds(1));
            Reservation next = waiting(61L, item, member, NOW.minus(Duration.ofDays(2)));
            readyReservations(expired);
            queue(next);
            eligible(member);

            int count = service.expireHolds();

            assertThat(count).isEqualTo(1);
            assertThat(expired.getStatus()).isEqualTo(ReservationStatus.EXPIRED);
            assertThat(next.getStatus()).isEqualTo(ReservationStatus.READY);
            assertThat(next.getAssignedCopy()).isSameAs(heldCopy);
            assertThat(next.getHoldUntil()).isEqualTo(HOLD_UNTIL);
            assertThat(heldCopy.getState()).isEqualTo(CopyState.RESERVED);
        }

        @Test
        @DisplayName("BR-07 expired hold with no eligible waiter -> copy AVAILABLE; expired reservation is not re-queued")
        void expiredHoldWithoutWaiterMakesCopyAvailable() {
            Reservation expired = ready(60L, item, holder, heldCopy, NOW.minus(Duration.ofHours(1)));
            readyReservations(expired);
            queue();

            int count = service.expireHolds();

            assertThat(count).isEqualTo(1);
            assertThat(expired.getStatus()).isEqualTo(ReservationStatus.EXPIRED);
            assertThat(expired.getStatus()).isNotEqualTo(ReservationStatus.WAITING);
            assertThat(heldCopy.getState()).isEqualTo(CopyState.AVAILABLE);
        }

        @Test
        @DisplayName("BR-07 holdIsValidAtExactExpiryInstant: now == holdUntil keeps the hold READY, 1 ns later expires")
        void holdIsValidAtExactExpiryInstant() {
            Item other = item(2L);
            Copy otherCopy = copy(20L, other, CopyState.RESERVED);
            Reservation atBoundary = ready(60L, item, holder, heldCopy, NOW);
            Reservation justPast = ready(62L, other, member, otherCopy, NOW.minusNanos(1));
            readyReservations(atBoundary, justPast);
            when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(2L, ReservationStatus.WAITING))
                    .thenReturn(List.of());

            int count = service.expireHolds();

            assertThat(count).isEqualTo(1);
            assertThat(justPast.getStatus()).isEqualTo(ReservationStatus.EXPIRED);
            assertThat(atBoundary.getStatus()).isEqualTo(ReservationStatus.READY);
            assertThat(atBoundary.getAssignedCopy()).isSameAs(heldCopy);
            assertThat(heldCopy.getState()).isEqualTo(CopyState.RESERVED);
            verify(reservations, never()).findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING);
        }

        @Test
        @DisplayName("BR-07 only holds strictly past holdUntil expire; returns the number expired")
        void countsOnlyExpiredHolds() {
            Item other = item(2L);
            Copy otherCopy = copy(20L, other, CopyState.RESERVED);
            Copy validCopy = copy(30L, other, CopyState.RESERVED);
            Reservation expired1 = ready(60L, item, holder, heldCopy, NOW.minus(Duration.ofDays(1)));
            Reservation expired2 = ready(62L, other, member, otherCopy, NOW.minusMillis(1));
            Reservation stillValid = ready(63L, other, member(9L), validCopy, NOW.plusSeconds(1));
            readyReservations(expired1, expired2, stillValid);
            queue();
            when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(2L, ReservationStatus.WAITING))
                    .thenReturn(List.of());

            int count = service.expireHolds();

            assertThat(count).isEqualTo(2);
            assertThat(expired1.getStatus()).isEqualTo(ReservationStatus.EXPIRED);
            assertThat(expired2.getStatus()).isEqualTo(ReservationStatus.EXPIRED);
            assertThat(stillValid.getStatus()).isEqualTo(ReservationStatus.READY);
            assertThat(heldCopy.getState()).isEqualTo(CopyState.AVAILABLE);
            assertThat(otherCopy.getState()).isEqualTo(CopyState.AVAILABLE);
            assertThat(validCopy.getState()).isEqualTo(CopyState.RESERVED);
        }

        @Test
        @DisplayName("BR-07 no READY reservations -> nothing expires")
        void nothingToExpire() {
            // repository mock returns an empty READY list by default

            assertThat(service.expireHolds()).isZero();
            verify(reservations).findByStatus(ReservationStatus.READY);
            verify(copies, never()).save(any());
        }
    }

    @Nested
    class Cancel {

        Member owner = member(7L);
        Member otherMember = member(8L);
        Member librarian = librarian(9L);
        Copy heldCopy = copy(10L, item, CopyState.RESERVED);

        private Reservation stored(Reservation r) {
            when(reservations.findById(r.getId())).thenReturn(Optional.of(r));
            return r;
        }

        private void actingAs(Member m) {
            when(members.findById(m.getId())).thenReturn(Optional.of(m));
        }

        @Test
        @DisplayName("BR-10 owner cancels own WAITING reservation -> CANCELLED, no copy is touched")
        void ownerCancelsWaiting() {
            Reservation r = stored(waiting(70L, item, owner, NOW.minus(Duration.ofDays(1))));
            actingAs(owner);

            Reservation result = service.cancel(70L, 7L);

            assertThat(result).isSameAs(r);
            assertThat(r.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
            verify(reservations).save(r);
            verify(copies, never()).save(any());
        }

        @Test
        @DisplayName("BR-10 owner cancels own READY reservation -> CANCELLED and copy released to next eligible waiter (BR-05)")
        void ownerCancelsReadyAndCopyGoesToNextWaiter() {
            Reservation r = stored(ready(71L, item, owner, heldCopy, HOLD_UNTIL));
            Reservation next = waiting(72L, item, otherMember, NOW.minus(Duration.ofDays(1)));
            actingAs(owner);
            when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING))
                    .thenReturn(List.of(next));
            when(loans.countByMemberIdAndStatus(8L, LoanStatus.ACTIVE)).thenReturn(0L);
            when(policy.maxActiveLoans(otherMember)).thenReturn(3);

            service.cancel(71L, 7L);

            assertThat(r.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
            assertThat(next.getStatus()).isEqualTo(ReservationStatus.READY);
            assertThat(next.getAssignedCopy()).isSameAs(heldCopy);
            assertThat(heldCopy.getState()).isEqualTo(CopyState.RESERVED);
        }

        @Test
        @DisplayName("BR-10 cancelling READY with no eligible waiter -> copy AVAILABLE")
        void cancelReadyWithoutWaiterMakesCopyAvailable() {
            Reservation r = stored(ready(71L, item, owner, heldCopy, HOLD_UNTIL));
            actingAs(owner);
            when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING))
                    .thenReturn(List.of());

            service.cancel(71L, 7L);

            assertThat(r.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
            assertThat(heldCopy.getState()).isEqualTo(CopyState.AVAILABLE);
        }

        @Test
        @DisplayName("BR-10 authorization: a LIBRARIAN may cancel any member's reservation")
        void librarianCancelsAnyReservation() {
            Reservation r = stored(waiting(70L, item, owner, NOW.minus(Duration.ofDays(1))));
            actingAs(librarian);

            service.cancel(70L, 9L);

            assertThat(r.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
            verify(reservations).save(r);
        }

        @Test
        @DisplayName("BR-10 a LIBRARIAN cancelling a member's READY reservation -> CANCELLED and copy re-allocated (BR-05)")
        void librarianCancelsReadyAndCopyIsReleased() {
            Reservation r = stored(ready(71L, item, owner, heldCopy, HOLD_UNTIL));
            Reservation next = waiting(72L, item, otherMember, NOW.minus(Duration.ofDays(1)));
            actingAs(librarian);
            when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING))
                    .thenReturn(List.of(next));
            when(loans.countByMemberIdAndStatus(8L, LoanStatus.ACTIVE)).thenReturn(0L);
            when(policy.maxActiveLoans(otherMember)).thenReturn(3);

            service.cancel(71L, 9L);

            assertThat(r.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
            assertThat(next.getStatus()).isEqualTo(ReservationStatus.READY);
            assertThat(next.getAssignedCopy()).isSameAs(heldCopy);
            assertThat(heldCopy.getState()).isEqualTo(CopyState.RESERVED);
            verify(copies).save(heldCopy);
        }

        // ---- SR-13 cancel reason (gap found in LIB-32a, see docs/evidence/tdd/LIB-32a-notes.md) ----

        @Test
        @DisplayName("SR-13 owner cancels -> cancel reason \"cancelled by member\" is stored")
        void ownerCancelStoresMemberReason() {
            Reservation r = stored(waiting(70L, item, owner, NOW.minus(Duration.ofDays(1))));
            actingAs(owner);

            service.cancel(70L, 7L);

            assertThat(r.getCancelReason()).isEqualTo("cancelled by member");
            verify(reservations).save(r);
        }

        @Test
        @DisplayName("SR-13 a LIBRARIAN cancels a member's READY reservation -> cancel reason \"cancelled by the library\" is stored")
        void librarianCancelStoresLibraryReason() {
            Reservation r = stored(ready(71L, item, owner, heldCopy, HOLD_UNTIL));
            actingAs(librarian);
            when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING))
                    .thenReturn(List.of());

            service.cancel(71L, 9L);

            assertThat(r.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
            assertThat(r.getCancelReason()).isEqualTo("cancelled by the library");
        }

        @Test
        @DisplayName("SR-13 a rejected cancel stores no reason")
        void rejectedCancelStoresNoReason() {
            Reservation r = stored(ready(71L, item, owner, heldCopy, HOLD_UNTIL));
            actingAs(otherMember);

            assertThatThrownBy(() -> service.cancel(71L, 8L)).isInstanceOf(NotAuthorizedException.class);

            assertThat(r.getCancelReason()).isNull();
        }

        @Test
        @DisplayName("BR-10 authorization: another member may not cancel -> NotAuthorizedException, nothing changes")
        void otherMemberIsNotAuthorized() {
            Reservation r = stored(ready(71L, item, owner, heldCopy, HOLD_UNTIL));
            actingAs(otherMember);

            assertThatThrownBy(() -> service.cancel(71L, 8L)).isInstanceOf(NotAuthorizedException.class);

            assertThat(r.getStatus()).isEqualTo(ReservationStatus.READY);
            assertThat(heldCopy.getState()).isEqualTo(CopyState.RESERVED);
            verify(reservations, never()).save(any());
        }

        @Test
        @DisplayName("BR-10 authorization is checked before state: other member on a closed reservation -> NotAuthorized")
        void authorizationIsCheckedBeforeState() {
            Reservation r = waiting(70L, item, owner, NOW.minus(Duration.ofDays(1)));
            r.setStatus(ReservationStatus.CANCELLED);
            stored(r);
            actingAs(otherMember);

            assertThatThrownBy(() -> service.cancel(70L, 8L)).isInstanceOf(NotAuthorizedException.class);
        }

        @ParameterizedTest(name = "BR-10 state transition: {0} reservation cannot be cancelled")
        @EnumSource(value = ReservationStatus.class, names = {"FULFILLED", "CANCELLED", "EXPIRED"})
        @DisplayName("BR-10 FULFILLED/CANCELLED/EXPIRED cannot be cancelled -> InvalidStateTransitionException")
        void closedReservationCannotBeCancelled(ReservationStatus closed) {
            Reservation r = waiting(70L, item, owner, NOW.minus(Duration.ofDays(1)));
            r.setStatus(closed);
            stored(r);
            actingAs(owner);

            assertThatThrownBy(() -> service.cancel(70L, 7L)).isInstanceOf(InvalidStateTransitionException.class);

            assertThat(r.getStatus()).isEqualTo(closed);
            verify(reservations, never()).save(any());
        }

        @Test
        @DisplayName("BR-10 invalid input: unknown reservation -> NotFoundException")
        void unknownReservationIsNotFound() {
            when(reservations.findById(99L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.cancel(99L, 7L)).isInstanceOf(NotFoundException.class);
        }

        @Test
        @DisplayName("BR-10 invalid input: unknown acting member -> NotFoundException")
        void unknownActingMemberIsNotFound() {
            stored(waiting(70L, item, owner, NOW.minus(Duration.ofDays(1))));
            when(members.findById(99L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.cancel(70L, 99L)).isInstanceOf(NotFoundException.class);
        }
    }

    @Test
    @DisplayName("BR-06 invalid input: unknown item -> NotFoundException")
    void unknownItemIsNotFound() {
        when(items.findByIdForUpdate(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.reserve(99L, 7L)).isInstanceOf(NotFoundException.class);
        verify(reservations, never()).save(any());
    }

    @Test
    @DisplayName("BR-06 invalid input: unknown member -> NotFoundException")
    void unknownMemberIsNotFound() {
        when(items.findByIdForUpdate(1L)).thenReturn(Optional.of(item));
        when(members.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.reserve(1L, 99L)).isInstanceOf(NotFoundException.class);
        verify(reservations, never()).save(any());
    }

    /**
     * Review PR-LIB-24 C-02 (a): every queue operation takes the item lock BEFORE it reads queue or copy
     * state, and decides on the state as re-read under the lock. Moving a lock call after the read
     * fails these tests (docs/evidence/tdd/LIB-24-inorder-check.txt).
     */
    @Nested
    class LockBeforeRead {

        Member owner = member(7L);
        Copy heldCopy = copy(10L, item, CopyState.RESERVED);

        private void emptyQueue(long itemId) {
            when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(itemId, ReservationStatus.WAITING))
                    .thenReturn(List.of());
        }

        @Test
        @DisplayName("BR-08 reserve: item row lock before the copy counts and the member's open reservations are read")
        void reserveLocksItemBeforeReadingState() {
            when(items.findByIdForUpdate(1L)).thenReturn(Optional.of(item));
            when(members.findById(7L)).thenReturn(Optional.of(owner));
            when(copies.countByItemIdAndState(1L, CopyState.AVAILABLE)).thenReturn(0L);
            when(copies.countByItemIdAndStateNot(1L, CopyState.WITHDRAWN)).thenReturn(1L);
            when(reservations.findByMemberIdOrderByCreatedAtDesc(7L)).thenReturn(List.of());
            when(reservations.save(any(Reservation.class))).thenAnswer(inv -> inv.getArgument(0));

            service.reserve(1L, 7L);

            InOrder order = inOrder(items, copies, loans, reservations);
            order.verify(items).findByIdForUpdate(1L);
            order.verify(copies).countByItemIdAndState(1L, CopyState.AVAILABLE);
            order.verify(copies).countByItemIdAndStateNot(1L, CopyState.WITHDRAWN);
            order.verify(loans).existsByMemberIdAndCopyItemIdAndStatus(7L, 1L, LoanStatus.ACTIVE);
            order.verify(reservations).existsByItemIdAndMemberIdAndStatusIn(1L, 7L, EnumSet.of(ReservationStatus.WAITING, ReservationStatus.READY));
            order.verify(reservations).save(any(Reservation.class));
        }

        @Test
        @DisplayName("BR-08 cancel: lockFor(reservation) before the reservation is changed and its copy re-allocated")
        void cancelLocksItemBeforeChangingState() {
            Reservation r = ready(71L, item, owner, heldCopy, HOLD_UNTIL);
            when(reservations.findById(71L)).thenReturn(Optional.of(r));
            when(members.findById(7L)).thenReturn(Optional.of(owner));
            emptyQueue(1L);

            service.cancel(71L, 7L);

            InOrder order = inOrder(queueLock, reservations, copies);
            order.verify(queueLock).lockFor(r);
            order.verify(reservations).save(r);
            order.verify(reservations).findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING);
            order.verify(copies).save(heldCopy);
        }

        @Test
        @DisplayName("BR-08 cancel decides on the state re-read under the lock (hold expired meanwhile -> rejected, nothing changes)")
        void cancelUsesStateReadUnderTheLock() {
            Reservation r = ready(71L, item, owner, heldCopy, HOLD_UNTIL);
            when(reservations.findById(71L)).thenReturn(Optional.of(r));
            when(members.findById(7L)).thenReturn(Optional.of(owner));
            doAnswer(inv -> { r.setStatus(ReservationStatus.EXPIRED); return null; }).when(queueLock).lockFor(r);

            assertThatThrownBy(() -> service.cancel(71L, 7L)).isInstanceOf(InvalidStateTransitionException.class);
            verify(reservations, never()).save(any());
            verify(copies, never()).save(any());
        }

        @Test
        @DisplayName("BR-08 expireHolds: per hold, item lock -> re-read -> close; items locked in ascending id")
        void expireHoldsLocksEachItemBeforeReReadingInAscendingOrder() {
            Item other = item(2L);
            Copy otherCopy = copy(20L, other, CopyState.RESERVED);
            Reservation onItem2 = ready(60L, other, owner, otherCopy, NOW.minusSeconds(1));
            Reservation onItem1 = ready(61L, item, member(8L), heldCopy, NOW.minusSeconds(1));
            // the repository returns item 2 first; the service must still lock item 1 first
            when(reservations.findByStatus(ReservationStatus.READY)).thenReturn(List.of(onItem2, onItem1));
            when(reservations.findById(60L)).thenReturn(Optional.of(onItem2));
            when(reservations.findById(61L)).thenReturn(Optional.of(onItem1));
            emptyQueue(1L);
            emptyQueue(2L);

            assertThat(service.expireHolds()).isEqualTo(2);

            InOrder order = inOrder(queueLock, reservations);
            order.verify(queueLock).lock(1L);
            order.verify(reservations).findById(61L);
            order.verify(reservations).save(onItem1);
            order.verify(queueLock).lock(2L);
            order.verify(reservations).findById(60L);
            order.verify(reservations).save(onItem2);
        }

        @Test
        @DisplayName("BR-08 expireHolds decides on the state re-read under the lock (cancelled meanwhile -> not expired)")
        void expireHoldsUsesStateReadUnderTheLock() {
            Reservation r = ready(61L, item, owner, heldCopy, NOW.minusSeconds(1));
            when(reservations.findByStatus(ReservationStatus.READY)).thenReturn(List.of(r));
            when(reservations.findById(61L)).thenReturn(Optional.of(r));
            doAnswer(inv -> { r.setStatus(ReservationStatus.CANCELLED); return null; }).when(queueLock).lock(1L);

            assertThat(service.expireHolds()).isZero();
            assertThat(r.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
            verify(reservations, never()).save(any());
            verify(copies, never()).save(any());
        }
    }
}
