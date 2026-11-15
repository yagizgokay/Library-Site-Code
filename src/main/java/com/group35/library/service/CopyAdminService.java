package com.group35.library.service;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.InvalidStateTransitionException;
import com.group35.library.domain.LibraryException;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.WithdrawalReason;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ReservationRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * BR-09 (SRS SR-11, SR-12): withdraw a copy from circulation.
 * Authorisation (LIBRARIAN only, BR-12 / SR-14) is enforced in the web layer, not here.
 * Takes the Item lock ({@link ItemQueueLock}) before any state is read (SR-20, review PR-LIB-31 C-01).
 */
@Service
@Transactional
public class CopyAdminService {
    /** SR-12: cancel reason shown on the member's reservation page. */
    static final String TITLE_WITHDRAWN = "title withdrawn";

    private final CopyRepository copies;
    private final ReservationRepository reservations;
    private final ItemQueueLock queueLock;

    public CopyAdminService(CopyRepository copies, ReservationRepository reservations, ItemQueueLock queueLock) {
        this.copies = copies;
        this.reservations = reservations;
        this.queueLock = queueLock;
    }

    /** Circulation desk (LIB-32b, UR-07): withdraw by scanned barcode. */
    public Copy withdrawByBarcode(String barcode, WithdrawalReason reason) {
        String code = barcode == null ? "" : barcode.strip();
        Copy copy = copies.findByBarcode(code)
                .orElseThrow(() -> new NotFoundException("No copy with barcode " + code + "."));
        return withdraw(copy.getId(), reason);
    }

    public Copy withdraw(long copyId, WithdrawalReason reason) {
        if (reason == null) {
            throw new LibraryException("REASON_REQUIRED",
                    "A withdrawal reason is required (LOST, DAMAGED, OUTDATED or OTHER).");
        }
        Copy copy = copies.findById(copyId)
                .orElseThrow(() -> new NotFoundException("No copy with id " + copyId + "."));
        // BR-08 c / SR-20: serialise with other queue operations on this item (two desks withdrawing the
        // last two copies must not both skip the SR-12 cascade), then re-read the copy under the lock.
        queueLock.lockFor(copy);
        if (copy.getState() != CopyState.AVAILABLE) {
            throw new InvalidStateTransitionException("Copy " + copy.getBarcode() + " is " + copy.getState()
                    + "; only an AVAILABLE copy can be withdrawn.");
        }
        copy.setState(CopyState.WITHDRAWN);
        copy.setWithdrawalReason(reason);
        copies.save(copy);
        cancelWaitersIfTitleGone(copy.getItem().getId());
        return copy;
    }

    /** SR-12: with no non-WITHDRAWN copy left, no WAITING reservation can ever be served. */
    private void cancelWaitersIfTitleGone(Long itemId) {
        if (copies.countByItemIdAndStateNot(itemId, CopyState.WITHDRAWN) > 0) {
            return;
        }
        for (Reservation r : reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(itemId, ReservationStatus.WAITING)) {
            r.setStatus(ReservationStatus.CANCELLED);
            r.setCancelReason(TITLE_WITHDRAWN);
            reservations.save(r);
        }
    }
}
