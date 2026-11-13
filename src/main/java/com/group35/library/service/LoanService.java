package com.group35.library.service;

import com.group35.library.domain.BorrowingLimitExceededException;
import com.group35.library.domain.ConcurrentLoanException;
import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyNotAvailableException;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.Loan;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.Member;
import com.group35.library.domain.MemberInactiveException;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Lending a copy to a member (BR-01, BR-02, BR-03, BR-04, BR-08). */
@Service
public class LoanService {
    private static final Logger log = LoggerFactory.getLogger(LoanService.class);

    /** SR-10 loser message (SRS §7.1). */
    static final String JUST_LENT = "Copy was just lent by another desk.";
    static final String HELD_FOR_ANOTHER = "This copy is held for another member.";
    /** Due dates are shown as the desk's calendar date (review PR-LIB-10 C-01). */
    static final ZoneId DESK_ZONE = ZoneId.of("Europe/Istanbul");
    private static final DateTimeFormatter DUE_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy").withZone(DESK_ZONE);

    private final CopyRepository copies;
    private final MemberRepository members;
    private final LoanRepository loans;
    private final ReservationRepository reservations;
    private final BorrowingLimitPolicy limitPolicy;
    private final LibraryProperties props;
    private final Clock clock;
    private final ItemQueueLock queueLock;
    private final EntityManager em;

    public LoanService(CopyRepository copies, MemberRepository members, LoanRepository loans,
                       ReservationRepository reservations, BorrowingLimitPolicy limitPolicy,
                       LibraryProperties props, Clock clock, ItemQueueLock queueLock, EntityManager em) {
        this.copies = copies;
        this.members = members;
        this.loans = loans;
        this.reservations = reservations;
        this.limitPolicy = limitPolicy;
        this.props = props;
        this.clock = clock;
        this.queueLock = queueLock;
        this.em = em;
    }

    /**
     * Lends {@code copyId} to {@code memberId}. Every check runs before anything is changed, so a
     * rejected request leaves copy, loans and reservations untouched. Locks: Item, then Member (ADR-002).
     */
    @Transactional
    public Loan borrow(long copyId, long memberId) {
        Copy copy = copies.findById(copyId)
                .orElseThrow(() -> new NotFoundException("No copy with id " + copyId + "."));
        return lend(copy, memberId);
    }

    /** Desk entry point (SRS §7.1): the librarian scans or types the copy's barcode. */
    @Transactional
    public Loan borrowByBarcode(String barcode, long memberId) {
        Copy copy = copies.findByBarcode(barcode)
                .orElseThrow(() -> new NotFoundException("No copy with barcode " + barcode + "."));
        return lend(copy, memberId);
    }

    /**
     * Circulation desk (LIB-32b, RC-37): the librarian scans the barcode and types the member's username.
     * SRS §7.1 check order is kept: copy exists -> member exists/active -> copy state -> limit.
     */
    @Transactional
    public Loan lendAtDesk(String barcode, String username) {
        String code = barcode == null ? "" : barcode.strip();
        String user = username == null ? "" : username.strip();
        Copy copy = copies.findByBarcode(code)
                .orElseThrow(() -> new NotFoundException("No copy with barcode " + code + "."));
        long memberId = members.findByUsername(user)
                .orElseThrow(() -> new NotFoundException("No member with username " + user + "."))
                .getId();
        return lend(copy, memberId);
    }

    /** SRS §7.1 check order: copy exists (caller) -> member exists/active -> copy state -> limit. */
    private Loan lend(Copy copy, long memberId) {
        try {
            return lendUnderLocks(copy, memberId);
        } catch (PessimisticLockingFailureException e) {
            // review PR-LIB-13 C-05: a lock wait timeout or deadlock abort (incl. CannotAcquireLockException)
            // is a busy desk, not a system error; the transaction rolls back and the librarian may retry.
            log.info("BR-08: borrow of copy {} for member {} lost a row lock: {}", copy.getId(), memberId,
                    e.getMessage());
            throw new ConcurrentLoanException(JUST_LENT, e);
        }
    }

    /**
     * ADR-002 lock order Item -> Member -> Copy (review PR-LIB-24 C-01). The copy was read without a lock
     * only to find its item. The Item lock serialises the pickup with the queue operations of that item
     * (return, hold expiry, cancel, reserve, withdrawal), which all change copy state under the same lock;
     * the Member lock serialises the limit count (SR-19); then the copy is re-read and every decision is
     * taken on the state the database has under the locks. The Copy itself is never locked pessimistically:
     * its {@code @Version} stays the last line of defence (SR-10), checked by {@link #flushCopyVersion}.
     */
    private Loan lendUnderLocks(Copy copy, long memberId) {
        CopyState seenBeforeLocks = copy.getState();
        queueLock.lock(copy.getItem().getId());
        Member member = loadActiveMember(memberId);
        em.refresh(copy);   // nothing changed yet in this transaction, so refresh loses no pending change
        if (copy.getState() == CopyState.LOANED && seenBeforeLocks != CopyState.LOANED) {
            // SR-10 / SRS S-03: another desk lent it while this request waited for the locks
            throw new ConcurrentLoanException(JUST_LENT);
        }
        Optional<Reservation> heldForMember = ensureLendable(copy, member);
        ensureBelowLimit(member);

        Instant now = clock.instant();
        // BR-04: fixed 24 h days on an Instant, deliberately no calendar/DST logic (review PR-LIB-11 C-04)
        Instant dueAt = now.plus(Duration.ofDays(props.loanDays()));
        copy.setState(CopyState.LOANED);
        heldForMember.ifPresent(r -> r.setStatus(ReservationStatus.FULFILLED));   // BR-02
        Loan loan = loans.save(new Loan(copy, member, now, dueAt));
        flushCopyVersion(copy);
        return loan;
    }

    /**
     * BR-08 / ADR-002: forces the optimistic version check on the copy now, while we are still
     * inside the service, so the losing request gets a business exception instead of a raw
     * persistence exception at commit. The transaction rolls back, including the new loan.
     */
    private void flushCopyVersion(Copy copy) {
        try {
            copies.saveAndFlush(copy);
        } catch (OptimisticLockingFailureException e) {
            throw new ConcurrentLoanException(JUST_LENT, e);
        }
    }

    private Member loadActiveMember(long memberId) {
        Member member = members.findByIdForUpdate(memberId)   // BR-08: serialises borrows per member
                .orElseThrow(() -> new NotFoundException("No member with id " + memberId + "."));
        if (!member.isActive()) {
            throw new MemberInactiveException("Member account is inactive.");
        }
        return member;
    }

    /**
     * BR-01: only an AVAILABLE copy may be loaned; the LOANED message gives the due date.
     * BR-02: a RESERVED copy only to the member whose READY reservation holds it; that
     * reservation is returned so the caller can fulfil it once every check has passed.
     */
    private Optional<Reservation> ensureLendable(Copy copy, Member member) {
        // Exhaustive switch expression: a new CopyState will not compile until it is handled here.
        return switch (copy.getState()) {
            case AVAILABLE -> Optional.empty();
            case RESERVED -> Optional.of(readyReservationOf(member, copy));
            case LOANED -> throw new CopyNotAvailableException(onLoanMessage(copy));
            case WITHDRAWN -> throw new CopyNotAvailableException("This copy is withdrawn.");
        };
    }

    /** "This copy is on loan, due back on dd.MM.yyyy." - the date as the desk reads it (Europe/Istanbul). */
    private String onLoanMessage(Copy copy) {
        return loans.findByCopyIdAndStatus(copy.getId(), LoanStatus.ACTIVE)
                .map(l -> "This copy is on loan, due back on " + DUE_DATE.format(l.getDueAt()) + ".")
                .orElseGet(() -> {
                    log.warn("BR-01: copy {} is LOANED but has no ACTIVE loan; needs a data fix", copy.getId());
                    return "This copy is on loan.";
                });
    }

    /**
     * The member's READY reservation holding this copy; anyone else is told it is held (BR-12: no names).
     * A READY reservation whose holdUntil has passed but which the expiry run has not processed yet still
     * holds the copy (SR-02 grace window), so holdUntil is deliberately not checked here.
     */
    private Reservation readyReservationOf(Member member, Copy copy) {
        Optional<Reservation> ready = reservations.findByAssignedCopyIdAndStatus(copy.getId(), ReservationStatus.READY);
        if (ready.isEmpty()) {
            // review PR-LIB-12 C-06: a data error, not a hold; same user message, but make it visible
            log.warn("BR-02: copy {} is RESERVED but has no READY reservation; needs a data fix", copy.getId());
        }
        return ready.filter(r -> r.getMember().getId().equals(member.getId()))
                .orElseThrow(() -> new CopyNotAvailableException(HELD_FOR_ANOTHER));
    }

    /** BR-03: ACTIVE loans >= the member's limit means no new loan. */
    private void ensureBelowLimit(Member member) {
        int limit = limitPolicy.maxActiveLoans(member);
        long active = loans.countByMemberIdAndStatus(member.getId(), LoanStatus.ACTIVE);
        if (active >= limit) {
            throw new BorrowingLimitExceededException(
                    "Member already has " + active + " items on loan (limit " + limit + ").");
        }
    }
}
