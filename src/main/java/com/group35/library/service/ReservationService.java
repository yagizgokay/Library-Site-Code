package com.group35.library.service;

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
import com.group35.library.domain.Role;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** BR-06 (reserve), BR-07 (hold expiry), BR-10 (cancel). */
@Service
@Transactional
public class ReservationService {
    private static final Logger log = LoggerFactory.getLogger(ReservationService.class);
    /** BR-06: maximum WAITING + READY reservations per member. */
    static final int MAX_OPEN_RESERVATIONS = 5;
    /** SR-13 cancel reasons shown to the member in My library (SRS v1.1, review PR-LIB-5 C-13). */
    static final String CANCELLED_BY_MEMBER = "cancelled by member";
    static final String CANCELLED_BY_LIBRARY = "cancelled by the library";
    private static final Set<ReservationStatus> OPEN = EnumSet.of(ReservationStatus.WAITING, ReservationStatus.READY);
    private static final Comparator<Reservation> BY_ITEM =
            Comparator.comparing((Reservation r) -> r.getItem().getId()).thenComparing(Reservation::getId);

    private final ItemRepository items;
    private final MemberRepository members;
    private final CopyRepository copies;
    private final LoanRepository loans;
    private final ReservationRepository reservations;
    private final CopyAllocator allocator;
    private final Clock clock;
    private final ItemQueueLock queueLock;
    private final TransactionTemplate perHoldTransaction;

    public ReservationService(ItemRepository items, MemberRepository members, CopyRepository copies,
                              LoanRepository loans, ReservationRepository reservations, CopyAllocator allocator,
                              Clock clock, ItemQueueLock queueLock, PlatformTransactionManager txManager) {
        this.items = items;
        this.members = members;
        this.copies = copies;
        this.loans = loans;
        this.reservations = reservations;
        this.allocator = allocator;
        this.clock = clock;
        this.queueLock = queueLock;
        this.perHoldTransaction = new TransactionTemplate(txManager);
        this.perHoldTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Reservation reserve(long itemId, long memberId) {
        // BR-08: lock the item first, so the "no AVAILABLE copy" check cannot race a return
        Item item = items.findByIdForUpdate(itemId)
                .orElseThrow(() -> new NotFoundException("Item " + itemId + " not found"));
        Member member = members.findById(memberId)
                .orElseThrow(() -> new NotFoundException("Member " + memberId + " not found"));
        if (copies.countByItemIdAndState(itemId, CopyState.AVAILABLE) > 0) {
            throw new ReservationNotAllowedException("A copy of this item is available; borrow it instead of reserving");
        }
        if (copies.countByItemIdAndStateNot(itemId, CopyState.WITHDRAWN) == 0) {
            throw new ReservationNotAllowedException("This item has no copies that can be reserved");
        }
        if (loans.existsByMemberIdAndCopyItemIdAndStatus(memberId, itemId, LoanStatus.ACTIVE)) {
            throw new ReservationNotAllowedException("Member already has a copy of this item on loan");
        }
        if (reservations.existsByItemIdAndMemberIdAndStatusIn(itemId, memberId, OPEN)) {
            throw new ReservationNotAllowedException("Member already has a reservation for this item");
        }
        if (openReservationsOf(memberId) >= MAX_OPEN_RESERVATIONS) {
            throw new ReservationNotAllowedException(
                    "Member already has " + MAX_OPEN_RESERVATIONS + " open reservations (maximum)");
        }
        return reservations.save(new Reservation(item, member, clock.instant()));
    }

    /**
     * BR-10: the owner cancels a WAITING or READY reservation; a LIBRARIAN may cancel any. SR-13: the
     * stored reason is "cancelled by member" for the owner's cancel and "cancelled by the library" when a
     * librarian cancels another member's reservation.
     *
     * @param actingMemberId must be the authenticated principal's member id (BR-12), never a value taken
     *                       from the request (review PR-LIB-23 C-01)
     */
    public Reservation cancel(long reservationId, long actingMemberId) {
        Reservation r = reservations.findById(reservationId)
                .orElseThrow(() -> new NotFoundException("Reservation " + reservationId + " not found"));
        Member actor = members.findById(actingMemberId)
                .orElseThrow(() -> new NotFoundException("Member " + actingMemberId + " not found"));
        boolean byOwner = r.getMember().getId().equals(actor.getId());
        if (actor.getRole() != Role.LIBRARIAN && !byOwner) {
            throw new NotAuthorizedException("Members may cancel only their own reservations");
        }
        queueLock.lockFor(r); // BR-08: serialise with return/expiry on this item, then re-read the state
        if (!r.isOpen()) {
            throw new InvalidStateTransitionException("A " + r.getStatus() + " reservation cannot be cancelled");
        }
        r.setCancelReason(byOwner ? CANCELLED_BY_MEMBER : CANCELLED_BY_LIBRARY); // SR-13
        close(r, ReservationStatus.CANCELLED);
        return r;
    }

    /**
     * BR-07: runs periodically; a hold is still valid at exactly holdUntil. Returns the number expired.
     *
     * <p>Each hold is expired in its own transaction (review PR-LIB-22 C-01), so one broken hold, for
     * example a READY row without an assigned copy or an optimistic-lock conflict with a concurrent
     * loan, is rolled back, logged and skipped, and the other holds of the run still expire.
     */
    @Scheduled(cron = "${library.hold-expiry-cron}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int expireHolds() {
        Instant now = clock.instant();
        int expired = 0;
        int failed = 0;
        List<Reservation> ready = new ArrayList<>(reservations.findByStatus(ReservationStatus.READY));
        ready.sort(BY_ITEM); // BR-08: item locks are always taken in ascending item id, so runs cannot deadlock
        for (Reservation candidate : ready) {
            if (candidate.getHoldUntil() == null) {
                // review PR-LIB-22 C-03: such a hold would otherwise never expire, silently
                log.warn("BR-07: READY reservation {} has no holdUntil and cannot expire; needs a data fix",
                        candidate.getId());
                failed++;
                continue;
            }
            if (!candidate.isHoldExpiredAt(now)) {
                continue;
            }
            try {
                if (Boolean.TRUE.equals(perHoldTransaction.execute(tx -> expireIfStillDue(candidate, now)))) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.warn("BR-07: hold expiry of reservation {} failed and was rolled back; skipped in this run",
                        candidate.getId(), e);
                failed++;
            }
        }
        if (failed > 0) {
            log.warn("BR-07: hold expiry run finished with {} expired and {} failed", expired, failed);
        }
        return expired;
    }

    /** One hold, inside its own transaction: lock the item, re-read, re-check, then expire. */
    private boolean expireIfStillDue(Reservation candidate, Instant now) {
        queueLock.lock(candidate.getItem().getId());
        Reservation r = reservations.findById(candidate.getId()).orElse(null);
        if (r == null || !r.isHoldExpiredAt(now)) {
            return false; // a concurrent cancel, pickup or expiry closed it meanwhile
        }
        if (r.getAssignedCopy() == null) {
            throw new IllegalStateException("READY reservation " + r.getId() + " has no assigned copy");
        }
        close(r, ReservationStatus.EXPIRED);
        return true;
    }

    /**
     * Closes an open reservation (BR-07 expiry, BR-10 cancel) and, if it held a copy, hands that copy on
     * per BR-05. The reservation is closed first, then the copy is handed on. The allocator only
     * considers WAITING reservations, so the closed one is never offered the copy again.
     */
    private void close(Reservation r, ReservationStatus closedAs) {
        Copy heldCopy = r.getAssignedCopy();
        r.setStatus(closedAs);
        reservations.save(r);
        if (heldCopy != null) {
            allocator.allocate(heldCopy);
        }
    }

    private long openReservationsOf(long memberId) {
        return reservations.findByMemberIdOrderByCreatedAtDesc(memberId).stream().filter(Reservation::isOpen).count();
    }
}
