package com.group35.library.service;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.InvalidStateTransitionException;
import com.group35.library.domain.Loan;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.NotFoundException;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.LoanRepository;
import java.time.Clock;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** BR-05 / BR-11: returning a loaned copy and handing it to the reservation queue. */
@Service
@Transactional
public class ReturnService {
    /** SR-07 / SRS §7.2 message for a copy that is not LOANED. */
    static final String NOT_ON_LOAN = "This copy is not on loan and cannot be returned.";
    private final CopyRepository copies;
    private final LoanRepository loans;
    private final CopyAllocator allocator;
    private final Clock clock;
    private final ItemQueueLock queueLock;

    public ReturnService(CopyRepository copies, LoanRepository loans, CopyAllocator allocator, Clock clock,
                         ItemQueueLock queueLock) {
        this.copies = copies;
        this.loans = loans;
        this.allocator = allocator;
        this.clock = clock;
        this.queueLock = queueLock;
    }

    /**
     * Returns a LOANED copy (BR-11) and hands it to the reservation queue (BR-05).
     *
     * <p>Authorization (BR-12): LIBRARIAN only. This method takes no actor; the check belongs to the
     * web layer / {@code SecurityConfig} (review PR-LIB-20 C-05).
     */
    /** Circulation desk (LIB-32b, SRS §7.2): return by scanned barcode. */
    public Loan returnByBarcode(String barcode) {
        String code = barcode == null ? "" : barcode.strip();
        Copy copy = copies.findByBarcode(code)
                .orElseThrow(() -> new NotFoundException("No copy with barcode " + code + "."));
        return returnCopy(copy.getId());
    }

    public Loan returnCopy(long copyId) {
        Copy copy = copies.findById(copyId)
                .orElseThrow(() -> new NotFoundException("Copy " + copyId + " not found"));
        queueLock.lockFor(copy); // BR-08: serialise with other queue operations on this item, then re-read
        if (copy.getState() != CopyState.LOANED) {
            // SRS §7.2 error outcome, read out at the desk (NFR-08)
            throw new InvalidStateTransitionException(NOT_ON_LOAN);
        }
        Loan loan = loans.findByCopyIdAndStatus(copyId, LoanStatus.ACTIVE)
                .orElseThrow(() -> new InvalidStateTransitionException(
                        "Copy " + copy.getBarcode() + " is LOANED but has no active loan record; it cannot be returned"));
        loan.markReturned(clock.instant());
        loans.save(loan);
        allocator.allocate(copy);
        return loan;
    }
}
