package com.group35.library.service;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.Member;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * BR-05 allocation, the single place that decides where a freed copy goes. Used on return (BR-05),
 * hold expiry (BR-07) and cancellation of a READY reservation (BR-10).
 *
 * <p>The copy goes to the oldest (createdAt, then id) WAITING reservation of its item whose member
 * is eligible: active and below the BR-03 borrowing limit. Ineligible members are skipped and stay
 * WAITING. With no eligible waiter the copy becomes AVAILABLE.
 */
@Service
@Transactional
public class CopyAllocator {
    private static final Comparator<Reservation> QUEUE_ORDER =
            Comparator.comparing(Reservation::getCreatedAt).thenComparing(Reservation::getId);

    private final ReservationRepository reservations;
    private final LoanRepository loans;
    private final CopyRepository copies;
    private final BorrowingLimitPolicy policy;
    private final LibraryProperties props;
    private final Clock clock;
    private final ItemQueueLock queueLock;

    public CopyAllocator(ReservationRepository reservations, LoanRepository loans, CopyRepository copies,
                         BorrowingLimitPolicy policy, LibraryProperties props, Clock clock,
                         ItemQueueLock queueLock) {
        this.reservations = reservations;
        this.loans = loans;
        this.copies = copies;
        this.policy = policy;
        this.props = props;
        this.clock = clock;
        this.queueLock = queueLock;
    }

    /**
     * Precondition: the caller has already called {@link ItemQueueLock#lockFor} for this copy (or its
     * reservation) in the current transaction, so {@code copy} is the state re-read under the lock.
     * This method does not re-read the copy; a stale copy would only be caught by {@code @Version} at
     * flush, as a raw persistence exception (review PR-LIB-24 C-03).
     *
     * <p>Taking the item lock here again is defence in depth: the WAITING queue is always read under the
     * lock, even for a future caller that forgot it. Unit tests pin both locks separately (C-02 a).
     */
    public void allocate(Copy copy) {
        queueLock.lock(copy.getItem().getId());
        Optional<Reservation> next = firstEligibleWaiter(copy);
        if (next.isPresent()) {
            Reservation r = next.get();
            copy.setState(CopyState.RESERVED);
            r.setStatus(ReservationStatus.READY);
            r.setAssignedCopy(copy);
            r.setHoldUntil(clock.instant().plus(Duration.ofDays(props.holdDays())));
            reservations.save(r);
        } else {
            copy.setState(CopyState.AVAILABLE);
        }
        copies.save(copy);
    }

    private Optional<Reservation> firstEligibleWaiter(Copy copy) {
        List<Reservation> waiting = new ArrayList<>(reservations
                .findByItemIdAndStatusOrderByCreatedAtAscIdAsc(copy.getItem().getId(), ReservationStatus.WAITING));
        waiting.sort(QUEUE_ORDER); // defensive: the rule must not depend on the query's ORDER BY alone
        return waiting.stream().filter(r -> isEligible(r.getMember())).findFirst();
    }

    private boolean isEligible(Member member) {
        return member.isActive()
                && loans.countByMemberIdAndStatus(member.getId(), LoanStatus.ACTIVE) < policy.maxActiveLoans(member);
    }
}
