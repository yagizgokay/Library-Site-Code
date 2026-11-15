package com.group35.library.service;

import static com.group35.library.service.CirculationFixtures.CLOCK;
import static com.group35.library.service.CirculationFixtures.NOW;
import static com.group35.library.service.CirculationFixtures.copy;
import static com.group35.library.service.CirculationFixtures.item;
import static com.group35.library.service.CirculationFixtures.member;
import static com.group35.library.service.CirculationFixtures.ready;
import static com.group35.library.service.CirculationFixtures.waiting;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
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
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import com.group35.library.service.DeskQueryService.DeskLoan;
import com.group35.library.service.DeskQueryService.HoldRow;
import com.group35.library.service.DeskQueryService.LendPreview;
import com.group35.library.service.DeskQueryService.WaitingRow;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

/** LIB-32b desk read model: SR-17 lend confirmation, active loans, SR-16 hold shelf, SR-13 waiting list. */
@ExtendWith(MockitoExtension.class)
class DeskQueryServiceTest {

    @Mock CopyRepository copies;
    @Mock MemberRepository members;
    @Mock LoanRepository loans;
    @Mock ReservationRepository reservations;
    @Mock ReservationService reservationService;

    DeskQueryService service;
    final Item statistics = item(1L);
    final Item algebra = item(2L);
    final Member deniz = member(10L);
    final Member elif = member(11L);

    @BeforeEach
    void setUp() {
        service = new DeskQueryService(copies, members, loans, reservations, reservationService, CLOCK);
        ReflectionTestUtils.setField(statistics, "title", "Introduction to Statistics");
        ReflectionTestUtils.setField(algebra, "title", "Linear Algebra");
        ReflectionTestUtils.setField(deniz, "fullName", "Deniz Desk");
        ReflectionTestUtils.setField(elif, "fullName", "Elif Desk");
    }

    @Test
    @DisplayName("SR-17: preview shows the member's full name and the item title before confirm")
    void previewShowsMemberNameAndTitle() {
        Copy c = copy(5L, statistics, CopyState.AVAILABLE);
        when(copies.findByBarcode("C-5")).thenReturn(Optional.of(c));
        when(members.findByUsername("user10")).thenReturn(Optional.of(deniz));

        LendPreview p = service.preview(" C-5 ", " user10 ");

        assertThat(p).isEqualTo(new LendPreview("C-5", "Introduction to Statistics", CopyState.AVAILABLE,
                "user10", "Deniz Desk"));
    }

    @Test
    @DisplayName("SR-17: unknown barcode -> 'No copy with barcode B.' (no confirm offered)")
    void previewUnknownBarcode() {
        when(copies.findByBarcode("B-404")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.preview("B-404", "user10"))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("No copy with barcode B-404.");
    }

    @Test
    @DisplayName("RC-37: unknown username -> 'No member with username X.'")
    void previewUnknownUsername() {
        when(copies.findByBarcode("C-5")).thenReturn(Optional.of(copy(5L, statistics, CopyState.AVAILABLE)));
        when(members.findByUsername("nobody")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.preview("C-5", "nobody"))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("No member with username nobody.");
    }

    @Test
    @DisplayName("Active loans: overdue first, then by due date; overdue flag strictly after dueAt")
    void activeLoansOverdueFirst() {
        Loan dueLater = loan(1L, copy(21L, statistics, CopyState.LOANED), deniz, NOW.plus(Duration.ofDays(5)));
        Loan dueNow = loan(2L, copy(22L, statistics, CopyState.LOANED), elif, NOW);
        Loan overdue = loan(3L, copy(23L, algebra, CopyState.LOANED), deniz, NOW.minus(Duration.ofDays(2)));
        when(loans.findByStatusOrderByDueAtAsc(LoanStatus.ACTIVE)).thenReturn(List.of(overdue, dueNow, dueLater));

        List<DeskLoan> rows = service.activeLoans();

        assertThat(rows).extracting(DeskLoan::barcode).containsExactly("C-23", "C-22", "C-21");
        assertThat(rows).extracting(DeskLoan::overdue).containsExactly(true, false, false);
        assertThat(rows.get(0).memberName()).isEqualTo("Deniz Desk");
        assertThat(rows.get(0).title()).isEqualTo("Linear Algebra");
    }

    @Test
    @DisplayName("SR-16 / SR-09: hold shelf runs the expiry first, then lists READY holds by holdUntil")
    void holdShelfRunsExpiryFirstAndOrdersByHoldUntil() {
        Reservation later = ready(31L, algebra, elif, copy(42L, algebra, CopyState.RESERVED), NOW.plus(Duration.ofHours(30)));
        Reservation sooner = ready(30L, statistics, deniz, copy(41L, statistics, CopyState.RESERVED), NOW.plus(Duration.ofHours(5)));
        when(reservations.findByStatus(ReservationStatus.READY)).thenReturn(List.of(later, sooner));

        List<HoldRow> rows = service.holdShelf();

        InOrder order = inOrder(reservationService, reservations);
        order.verify(reservationService).expireHolds();
        order.verify(reservations).findByStatus(ReservationStatus.READY);
        assertThat(rows).containsExactly(
                new HoldRow(30L, "C-41", "Introduction to Statistics", "user10", "Deniz Desk", sooner.getHoldUntil()),
                new HoldRow(31L, "C-42", "Linear Algebra", "user11", "Elif Desk", later.getHoldUntil()));
    }

    @Test
    @DisplayName("SR-13: waiting reservations listed by title, then queue order (createdAt, id)")
    void waitingReservationsInQueueOrder() {
        Reservation a2 = waiting(52L, algebra, elif, NOW.minus(Duration.ofDays(1)));
        a2.setStatus(ReservationStatus.WAITING);
        Reservation s1 = waiting(50L, statistics, deniz, NOW.minus(Duration.ofDays(1)));
        Reservation a1 = waiting(51L, algebra, deniz, NOW.minus(Duration.ofDays(3)));
        when(reservations.findByStatus(ReservationStatus.WAITING)).thenReturn(List.of(a2, s1, a1));

        List<WaitingRow> rows = service.waitingReservations();

        assertThat(rows).extracting(WaitingRow::reservationId).containsExactly(50L, 51L, 52L);
    }

    @Test
    @DisplayName("SRS §7.2 output: after a return, the READY hold the copy was set aside for")
    void holdForCopyAfterReturn() {
        Copy c = copy(41L, statistics, CopyState.RESERVED);
        Reservation r = ready(30L, statistics, deniz, c, NOW.plus(Duration.ofDays(2)));
        when(copies.findByBarcode("C-41")).thenReturn(Optional.of(c));
        when(reservations.findByAssignedCopyIdAndStatus(41L, ReservationStatus.READY)).thenReturn(Optional.of(r));

        assertThat(service.holdForCopy("C-41")).contains(
                new HoldRow(30L, "C-41", "Introduction to Statistics", "user10", "Deniz Desk", r.getHoldUntil()));
    }

    @Test
    @DisplayName("SRS §7.2 output: a copy put back on the shelf has no hold")
    void noHoldForShelvedCopy() {
        Copy c = copy(41L, statistics, CopyState.AVAILABLE);
        when(copies.findByBarcode("C-41")).thenReturn(Optional.of(c));
        when(reservations.findByAssignedCopyIdAndStatus(41L, ReservationStatus.READY)).thenReturn(Optional.empty());

        assertThat(service.holdForCopy("C-41")).isEmpty();
    }

    private static Loan loan(long id, Copy copy, Member member, java.time.Instant dueAt) {
        Loan loan = new Loan(copy, member, dueAt.minus(Duration.ofDays(14)), dueAt);
        ReflectionTestUtils.setField(loan, "id", id);
        return loan;
    }
}
