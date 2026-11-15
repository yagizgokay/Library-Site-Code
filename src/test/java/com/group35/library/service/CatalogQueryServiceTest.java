package com.group35.library.service;

import static com.group35.library.service.CirculationFixtures.CLOCK;
import static com.group35.library.service.CirculationFixtures.HOLD_UNTIL;
import static com.group35.library.service.CirculationFixtures.NOW;
import static com.group35.library.service.CirculationFixtures.copy;
import static com.group35.library.service.CirculationFixtures.item;
import static com.group35.library.service.CirculationFixtures.member;
import static com.group35.library.service.CirculationFixtures.ready;
import static com.group35.library.service.CirculationFixtures.waiting;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.Item;
import com.group35.library.domain.Loan;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.Member;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.ReservationRepository;
import com.group35.library.service.CatalogQueryService.CatalogEntry;
import com.group35.library.service.CatalogQueryService.ItemDetail;
import com.group35.library.service.CatalogQueryService.MyLibrary;
import com.group35.library.service.CatalogQueryService.ReservationView;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** LIB-32a read model: SR-18 (search counts / earliest due date), SR-15 (no holder), RC-36 (queue position). */
@ExtendWith(MockitoExtension.class)
class CatalogQueryServiceTest {

    @Mock ItemRepository items;
    @Mock CopyRepository copies;
    @Mock LoanRepository loans;
    @Mock ReservationRepository reservations;

    CatalogQueryService service;

    Item item = item(1L);
    Member alice = member(7L);
    Member bob = member(8L);
    Member carol = member(9L);

    @BeforeEach
    void setUp() {
        service = new CatalogQueryService(items, copies, loans, reservations, CLOCK);
    }

    private static Loan loan(Copy copy, Member member, Instant dueAt) {
        return new Loan(copy, member, dueAt.minus(Duration.ofDays(14)), dueAt);
    }

    private void waitingQueue(Reservation... queue) {
        when(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(1L, ReservationStatus.WAITING))
                .thenReturn(List.of(queue));
    }

    @Nested
    @DisplayName("RC-36 queue position = 1 + WAITING reservations of the item created earlier (createdAt, then id)")
    class QueuePosition {

        @Test
        void onlyWaiterIsNumberOne() {
            Reservation r = waiting(10L, item, alice, NOW);
            waitingQueue(r);

            assertThat(service.queuePosition(r)).isEqualTo(1);
        }

        @Test
        void eachEarlierWaiterMovesYouOnePlaceBack() {
            Reservation first = waiting(10L, item, alice, NOW.minus(Duration.ofHours(2)));
            Reservation second = waiting(11L, item, bob, NOW.minus(Duration.ofHours(1)));
            Reservation third = waiting(12L, item, carol, NOW);
            waitingQueue(first, second, third);

            assertThat(service.queuePosition(first)).isEqualTo(1);
            assertThat(service.queuePosition(second)).isEqualTo(2);
            assertThat(service.queuePosition(third)).isEqualTo(3);
        }

        @Test
        void sameCreatedAtIsBrokenByLowerIdFirst() {
            Reservation lowId = waiting(20L, item, alice, NOW);
            Reservation highId = waiting(21L, item, bob, NOW);
            waitingQueue(lowId, highId);

            assertThat(service.queuePosition(highId)).isEqualTo(2);
            assertThat(service.queuePosition(lowId)).isEqualTo(1);
        }

        @Test
        void orderIsTakenFromCreatedAtNotFromIdOrListOrder() {
            // a reservation with a higher id but an earlier createdAt is still ahead (SR-06: createdAt, then id)
            Reservation olderHighId = waiting(30L, item, alice, NOW.minus(Duration.ofDays(1)));
            Reservation newerLowId = waiting(5L, item, bob, NOW);
            waitingQueue(newerLowId, olderHighId);

            assertThat(service.queuePosition(newerLowId)).isEqualTo(2);
            assertThat(service.queuePosition(olderHighId)).isEqualTo(1);
        }

        @Test
        void reservationThatIsNotWaitingHasNoPosition() {
            Reservation r = ready(10L, item, alice, copy(100L, item, CopyState.RESERVED), HOLD_UNTIL);

            assertThatThrownBy(() -> service.queuePosition(r)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("UR-01 / SR-18 catalogue search")
    class Search {

        @Test
        void countsAvailableCopiesAgainstCopiesNotWithdrawn() {
            when(items.findByTitleContainingIgnoreCaseOrAuthorContainingIgnoreCaseOrIsbnContaining("t", "t", "t"))
                    .thenReturn(List.of(item));
            when(copies.findByItemIdIn(anyCollection())).thenReturn(List.of(
                    copy(100L, item, CopyState.AVAILABLE), copy(101L, item, CopyState.LOANED),
                    copy(102L, item, CopyState.WITHDRAWN)));

            CatalogEntry row = service.search("t").get(0);

            assertThat(row.availableCopies()).isEqualTo(1);
            assertThat(row.totalCopies()).isEqualTo(2);
            assertThat(row.earliestDueAt()).as("a copy is on the shelf, so no due date").isNull();
            assertThat(row.reservable()).isFalse();
        }

        @Test
        void earliestDueDateWhenNoCopyIsAvailable() {
            Copy c1 = copy(100L, item, CopyState.LOANED);
            Copy c2 = copy(101L, item, CopyState.LOANED);
            Instant d1 = NOW.plus(Duration.ofDays(3));
            Instant d2 = NOW.plus(Duration.ofDays(9));
            when(items.findByTitleContainingIgnoreCaseOrAuthorContainingIgnoreCaseOrIsbnContaining("t", "t", "t"))
                    .thenReturn(List.of(item));
            when(copies.findByItemIdIn(anyCollection())).thenReturn(List.of(c1, c2));
            when(loans.findByCopyItemIdInAndStatus(anyCollection(), org.mockito.ArgumentMatchers.eq(LoanStatus.ACTIVE)))
                    .thenReturn(List.of(loan(c2, bob, d2), loan(c1, alice, d1)));

            CatalogEntry row = service.search("t").get(0);

            assertThat(row.availableCopies()).isZero();
            assertThat(row.totalCopies()).isEqualTo(2);
            assertThat(row.earliestDueAt()).isEqualTo(d1);
            assertThat(row.reservable()).isTrue();
        }

        @Test
        void onlyWithdrawnCopiesIsNotReservable() {
            when(items.findByTitleContainingIgnoreCaseOrAuthorContainingIgnoreCaseOrIsbnContaining("t", "t", "t"))
                    .thenReturn(List.of(item));
            when(copies.findByItemIdIn(anyCollection())).thenReturn(List.of(copy(100L, item, CopyState.WITHDRAWN)));

            CatalogEntry row = service.search("t").get(0);

            assertThat(row.totalCopies()).isZero();
            assertThat(row.reservable()).isFalse();
        }

        @Test
        void blankQueryListsTheWholeCatalogueByTitle() {
            when(items.findAllByOrderByTitleAsc()).thenReturn(List.of(item));

            assertThat(service.search("  ")).extracting(CatalogEntry::itemId).containsExactly(1L);
            assertThat(service.search(null)).extracting(CatalogEntry::itemId).containsExactly(1L);
        }

        @Test
        void queryIsTrimmedAndIsbnHyphensAreIgnored() {
            service.search(" 978-0-13 ");

            verify(items).findByTitleContainingIgnoreCaseOrAuthorContainingIgnoreCaseOrIsbnContaining(
                    "978-0-13", "978-0-13", "978013");
        }

        @Test
        void resultsAreSortedByTitle() {
            Item b = new Item("2", "Beta", "A", "C", 2020);
            Item a = new Item("1", "alpha", "A", "C", 2020);
            org.springframework.test.util.ReflectionTestUtils.setField(b, "id", 2L);
            org.springframework.test.util.ReflectionTestUtils.setField(a, "id", 3L);
            when(items.findByTitleContainingIgnoreCaseOrAuthorContainingIgnoreCaseOrIsbnContaining("a", "a", "a"))
                    .thenReturn(List.of(b, a));

            assertThat(service.search("a")).extracting(CatalogEntry::title).containsExactly("alpha", "Beta");
        }
    }

    @Nested
    @DisplayName("Item detail: copies with state and due date, never the borrower (SR-15)")
    class Detail {

        @Test
        void unknownItemIsNotFound() {
            when(items.findById(99L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.item(99L)).isInstanceOf(NotFoundException.class);
        }

        @Test
        void loanedCopyShowsDueDateAndOthersDoNot() {
            Copy onShelf = copy(100L, item, CopyState.AVAILABLE);
            Copy lent = copy(101L, item, CopyState.LOANED);
            Instant due = NOW.plus(Duration.ofDays(4));
            when(items.findById(1L)).thenReturn(Optional.of(item));
            when(copies.findByItemIdIn(anyCollection())).thenReturn(List.of(lent, onShelf));
            when(loans.findByCopyItemIdInAndStatus(anyCollection(), org.mockito.ArgumentMatchers.eq(LoanStatus.ACTIVE)))
                    .thenReturn(List.of(loan(lent, alice, due)));

            ItemDetail detail = service.item(1L);

            assertThat(detail.summary().availableCopies()).isEqualTo(1);
            assertThat(detail.copies()).extracting(CatalogQueryService.CopyView::barcode)
                    .containsExactly("C-100", "C-101");
            assertThat(detail.copies().get(0).dueAt()).isNull();
            assertThat(detail.copies().get(1).dueAt()).isEqualTo(due);
        }
    }

    @Nested
    @DisplayName("UR-06 My library")
    class MyLibraryPage {

        @Test
        void listsOnlyActiveLoansWithOverdueFlag() {
            Copy c1 = copy(100L, item, CopyState.LOANED);
            Copy c2 = copy(101L, item, CopyState.LOANED);
            Copy c3 = copy(102L, item, CopyState.AVAILABLE);
            Loan overdue = loan(c1, alice, NOW.minus(Duration.ofDays(1)));
            Loan current = loan(c2, alice, NOW.plus(Duration.ofDays(1)));
            Loan returned = loan(c3, alice, NOW.minus(Duration.ofDays(5)));
            returned.markReturned(NOW.minus(Duration.ofDays(6)));
            when(loans.findByMemberIdOrderByLoanedAtDesc(7L)).thenReturn(List.of(current, overdue, returned));
            when(reservations.findByMemberIdOrderByCreatedAtDesc(7L)).thenReturn(List.of());

            MyLibrary page = service.myLibrary(7L);

            assertThat(page.loans()).extracting(CatalogQueryService.LoanView::barcode).containsExactly("C-101", "C-100");
            assertThat(page.loans()).extracting(CatalogQueryService.LoanView::overdue).containsExactly(false, true);
        }

        @Test
        void loanDueExactlyNowIsNotOverdue() {
            Loan dueNow = loan(copy(100L, item, CopyState.LOANED), alice, NOW);
            when(loans.findByMemberIdOrderByLoanedAtDesc(7L)).thenReturn(List.of(dueNow));
            when(reservations.findByMemberIdOrderByCreatedAtDesc(7L)).thenReturn(List.of());

            assertThat(service.myLibrary(7L).loans().get(0).overdue()).isFalse();
        }

        @Test
        void waitingReservationShowsQueuePositionAndReadyShowsHoldUntil() {
            Reservation bobFirst = waiting(10L, item, bob, NOW.minus(Duration.ofHours(3)));
            Reservation aliceWaiting = waiting(11L, item, alice, NOW.minus(Duration.ofHours(1)));
            Item other = item(2L);
            Reservation aliceReady = ready(12L, other, alice, copy(200L, other, CopyState.RESERVED), HOLD_UNTIL);
            Reservation aliceCancelled = waiting(13L, other, alice, NOW.minus(Duration.ofDays(20)));
            aliceCancelled.setStatus(ReservationStatus.CANCELLED);
            aliceCancelled.setCancelReason("title withdrawn");
            when(loans.findByMemberIdOrderByLoanedAtDesc(7L)).thenReturn(List.of());
            when(reservations.findByMemberIdOrderByCreatedAtDesc(7L))
                    .thenReturn(List.of(aliceWaiting, aliceReady, aliceCancelled));
            waitingQueue(bobFirst, aliceWaiting);

            List<ReservationView> rows = service.myLibrary(7L).reservations();

            assertThat(rows).extracting(ReservationView::id).containsExactly(11L, 12L, 13L);
            assertThat(rows.get(0).queuePosition()).isEqualTo(2);
            assertThat(rows.get(0).cancellable()).isTrue();
            assertThat(rows.get(1).queuePosition()).isNull();
            assertThat(rows.get(1).holdUntil()).isEqualTo(HOLD_UNTIL);
            assertThat(rows.get(1).cancellable()).isTrue();
            assertThat(rows.get(2).cancelReason()).isEqualTo("title withdrawn");
            assertThat(rows.get(2).cancellable()).isFalse();
        }
    }
}
