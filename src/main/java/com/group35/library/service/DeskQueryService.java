package com.group35.library.service;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.Member;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import java.util.Comparator;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read model for the librarian circulation desk (LIB-32b): lend confirmation (SR-17), active loans with
 * overdue first, hold shelf (SR-16, expiry first per SR-09) and the open reservation list (SR-13).
 * Librarians may see member names here: BR-12 / SR-15 restrict only what members see.
 */
@Service
@Transactional(readOnly = true)
public class DeskQueryService {

    /** SR-17: what the desk shows before the librarian confirms a loan. */
    public record LendPreview(String barcode, String title, CopyState copyState, String username,
                              String memberName) { }

    public record DeskLoan(String barcode, String title, String username, String memberName,
                           Instant loanedAt, Instant dueAt, boolean overdue) { }

    /** A READY reservation on the hold shelf (SR-16). */
    public record HoldRow(Long reservationId, String barcode, String title, String username, String memberName,
                          Instant holdUntil) { }

    /** A WAITING reservation, which a librarian may cancel (SR-13). */
    public record WaitingRow(Long reservationId, String title, String username, String memberName,
                             Instant createdAt) { }

    private final CopyRepository copies;
    private final MemberRepository members;
    private final LoanRepository loans;
    private final ReservationRepository reservations;
    private final ReservationService reservationService;
    private final Clock clock;

    public DeskQueryService(CopyRepository copies, MemberRepository members, LoanRepository loans,
                            ReservationRepository reservations, ReservationService reservationService,
                            Clock clock) {
        this.copies = copies;
        this.members = members;
        this.loans = loans;
        this.reservations = reservations;
        this.reservationService = reservationService;
        this.clock = clock;
    }

    /** SR-17: copy first, then member (SRS §7.1 check order); the same messages as the loan itself. */
    public LendPreview preview(String barcode, String username) {
        Copy copy = copyByBarcode(barcode);
        String user = strip(username);
        Member member = members.findByUsername(user)
                .orElseThrow(() -> new NotFoundException("No member with username " + user + "."));
        return new LendPreview(copy.getBarcode(), copy.getItem().getTitle(), copy.getState(),
                member.getUsername(), member.getFullName());
    }

    /** Active loans, overdue first (strictly after dueAt, as in My library), then by due date. */
    public List<DeskLoan> activeLoans() {
        Instant now = clock.instant();
        return loans.findByStatusOrderByDueAtAsc(LoanStatus.ACTIVE).stream()
                .map(l -> new DeskLoan(l.getCopy().getBarcode(), l.getCopy().getItem().getTitle(),
                        l.getMember().getUsername(), l.getMember().getFullName(), l.getLoanedAt(), l.getDueAt(),
                        l.isOverdue(now)))
                .sorted(Comparator.comparing((DeskLoan d) -> !d.overdue()).thenComparing(DeskLoan::dueAt))
                .toList();
    }

    /**
     * SR-16: runs the hold expiry (SR-09) first, then lists READY holds by holdUntil. Not in a
     * transaction itself: the expiry commits each hold in its own transaction before the list is read.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<HoldRow> holdShelf() {
        reservationService.expireHolds();
        return reservations.findByStatus(ReservationStatus.READY).stream()
                .sorted(Comparator.comparing(Reservation::getHoldUntil,
                        Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(Reservation::getId))
                .map(DeskQueryService::holdRow)
                .toList();
    }

    /** WAITING reservations by title, then queue order (createdAt, id; SR-06). */
    public List<WaitingRow> waitingReservations() {
        return reservations.findByStatus(ReservationStatus.WAITING).stream()
                .sorted(Comparator.comparing((Reservation r) -> r.getItem().getTitle())
                        .thenComparing(Reservation::getCreatedAt).thenComparing(Reservation::getId))
                .map(r -> new WaitingRow(r.getId(), r.getItem().getTitle(), r.getMember().getUsername(),
                        r.getMember().getFullName(), r.getCreatedAt()))
                .toList();
    }

    /** After a return: the READY hold the copy was set aside for, if any (SRS §7.2 output). */
    public Optional<HoldRow> holdForCopy(String barcode) {
        Copy copy = copyByBarcode(barcode);
        return reservations.findByAssignedCopyIdAndStatus(copy.getId(), ReservationStatus.READY)
                .map(DeskQueryService::holdRow);
    }

    private Copy copyByBarcode(String barcode) {
        String code = strip(barcode);
        return copies.findByBarcode(code)
                .orElseThrow(() -> new NotFoundException("No copy with barcode " + code + "."));
    }

    private static HoldRow holdRow(Reservation r) {
        Copy c = r.getAssignedCopy();
        return new HoldRow(r.getId(), c == null ? "" : c.getBarcode(), r.getItem().getTitle(),
                r.getMember().getUsername(), r.getMember().getFullName(), r.getHoldUntil());
    }

    private static String strip(String s) {
        return s == null ? "" : s.strip();
    }
}
