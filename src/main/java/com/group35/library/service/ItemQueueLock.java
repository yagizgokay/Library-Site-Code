package com.group35.library.service;

import com.group35.library.domain.Copy;
import com.group35.library.domain.Item;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.repo.ItemRepository;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * BR-08 (review PR-LIB-5 C-02 b): every queue operation on an item first takes a pessimistic write
 * lock on the Item row, so two operations on the same item never read the same WAITING queue. The
 * lock lasts until the caller's transaction ends; taking it again in the same transaction is harmless.
 *
 * <p>Entities the caller loaded before the lock may be stale, so the {@code lockFor} variants also
 * re-read them from the database once the lock is held.
 *
 * <p>Precondition of the {@code lockFor} variants (review PR-LIB-24 C-04): the entity passed in, and
 * for a reservation its assigned copy, must have <b>no unflushed changes</b>. {@code EntityManager.refresh}
 * overwrites pending changes silently, and the lock query on {@code Item} does not auto-flush them.
 * All current callers lock before they change anything (pinned by the lock-before-read unit tests).
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class ItemQueueLock {
    private final ItemRepository items;
    private final EntityManager em;

    public ItemQueueLock(ItemRepository items, EntityManager em) {
        this.items = items;
        this.em = em;
    }

    public Item lock(long itemId) {
        return items.findByIdForUpdate(itemId)
                .orElseThrow(() -> new NotFoundException("Item " + itemId + " not found"));
    }

    /** Locks the copy's item, then re-reads the copy. */
    public void lockFor(Copy copy) {
        lock(copy.getItem().getId());
        em.refresh(copy);
    }

    /** Locks the reservation's item, then re-reads the reservation and its assigned copy. */
    public void lockFor(Reservation reservation) {
        lock(reservation.getItem().getId());
        em.refresh(reservation);
        if (reservation.getAssignedCopy() != null) {
            em.refresh(reservation.getAssignedCopy());
        }
    }
}
