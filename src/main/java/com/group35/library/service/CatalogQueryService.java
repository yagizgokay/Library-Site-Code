package com.group35.library.service;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.Item;
import com.group35.library.domain.Loan;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read model for the member-facing pages (LIB-32a): catalogue search (UR-01, SR-18), item detail and
 * "My library" (UR-04, UR-06, RC-36 queue position). Never exposes who holds a copy (SR-15, NFR-06).
 */
@Service
@Transactional(readOnly = true)
public class CatalogQueryService {

    /** One catalogue row. {@code earliestDueAt} is set only when no copy is AVAILABLE (SR-18). */
    public record CatalogEntry(Long itemId, String title, String author, String isbn, String category,
                               long availableCopies, long totalCopies, Instant earliestDueAt) {
        /** Show the Reserve button: nothing on the shelf, but at least one copy not withdrawn (BR-06 a, b). */
        public boolean reservable() {
            return availableCopies == 0 && totalCopies > 0;
        }
    }

    /** A copy on the item page: barcode, state and, for a LOANED copy, its due date. No borrower. */
    public record CopyView(String barcode, CopyState state, Instant dueAt) { }

    public record ItemDetail(CatalogEntry summary, List<CopyView> copies) { }

    public record LoanView(String title, String barcode, Instant loanedAt, Instant dueAt, boolean overdue) { }

    /** {@code queuePosition} is set only for WAITING reservations (RC-36). */
    public record ReservationView(Long id, Long itemId, String title, ReservationStatus status, Instant createdAt,
                                  Instant holdUntil, Integer queuePosition, String cancelReason) {
        public boolean cancellable() {
            return status == ReservationStatus.WAITING || status == ReservationStatus.READY;
        }
    }

    public record MyLibrary(List<LoanView> loans, List<ReservationView> reservations) { }

    /** SR-06 queue order: createdAt, then id. */
    private static final Comparator<Reservation> QUEUE_ORDER =
            Comparator.comparing(Reservation::getCreatedAt).thenComparing(Reservation::getId);

    private final ItemRepository items;
    private final CopyRepository copies;
    private final LoanRepository loans;
    private final ReservationRepository reservations;
    private final Clock clock;

    public CatalogQueryService(ItemRepository items, CopyRepository copies, LoanRepository loans,
                               ReservationRepository reservations, Clock clock) {
        this.items = items;
        this.copies = copies;
        this.loans = loans;
        this.reservations = reservations;
        this.clock = clock;
    }

    /** SR-18: case-insensitive substring of title or author, or ISBN (hyphens ignored); blank lists everything. */
    public List<CatalogEntry> search(String query) {
        String q = query == null ? "" : query.trim();
        List<Item> found = q.isEmpty()
                ? items.findAllByOrderByTitleAsc()
                : items.findByTitleContainingIgnoreCaseOrAuthorContainingIgnoreCaseOrIsbnContaining(
                        q, q, q.replace("-", ""));
        if (found.isEmpty()) {
            return List.of();
        }
        Stock stock = stockOf(found.stream().map(Item::getId).toList());
        return found.stream()
                .sorted(Comparator.comparing(Item::getTitle, String.CASE_INSENSITIVE_ORDER))
                .map(stock::entry)
                .toList();
    }

    public ItemDetail item(long itemId) {
        Item item = items.findById(itemId).orElseThrow(() -> new NotFoundException("Item " + itemId + " not found"));
        Stock stock = stockOf(List.of(itemId));
        List<CopyView> copyViews = stock.copiesOf(itemId).stream()
                .sorted(Comparator.comparing(Copy::getBarcode))
                .map(c -> new CopyView(c.getBarcode(), c.getState(), stock.dueAt(c)))
                .toList();
        return new ItemDetail(stock.entry(item), copyViews);
    }

    /** UR-06: the member's own ACTIVE loans and all their reservations (newest first). */
    public MyLibrary myLibrary(long memberId) {
        Instant now = clock.instant();
        List<LoanView> loanViews = loans.findByMemberIdOrderByLoanedAtDesc(memberId).stream()
                .filter(l -> l.getStatus() == LoanStatus.ACTIVE)
                .map(l -> new LoanView(l.getCopy().getItem().getTitle(), l.getCopy().getBarcode(), l.getLoanedAt(),
                        l.getDueAt(), l.isOverdue(now)))
                .toList();
        Map<Long, List<Reservation>> queues = new HashMap<>();
        List<ReservationView> reservationViews = reservations.findByMemberIdOrderByCreatedAtDesc(memberId).stream()
                .map(r -> new ReservationView(r.getId(), r.getItem().getId(), r.getItem().getTitle(), r.getStatus(),
                        r.getCreatedAt(), r.getHoldUntil(),
                        r.getStatus() == ReservationStatus.WAITING
                                ? positionIn(r, queues.computeIfAbsent(r.getItem().getId(), this::waitingQueueOf))
                                : null,
                        r.getCancelReason()))
                .toList();
        return new MyLibrary(loanViews, reservationViews);
    }

    /** RC-36: 1 + number of WAITING reservations of the same item that are ahead in SR-06 order. */
    public int queuePosition(Reservation reservation) {
        if (reservation.getStatus() != ReservationStatus.WAITING) {
            throw new IllegalArgumentException("Only a WAITING reservation has a queue position");
        }
        return positionIn(reservation, waitingQueueOf(reservation.getItem().getId()));
    }

    private List<Reservation> waitingQueueOf(Long itemId) {
        return reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(itemId, ReservationStatus.WAITING);
    }

    /** Counts by comparison, so the result does not depend on the order in which the queue was read. */
    private static int positionIn(Reservation reservation, List<Reservation> waitingQueue) {
        long ahead = waitingQueue.stream()
                .filter(other -> other.getStatus() == ReservationStatus.WAITING)
                .filter(other -> QUEUE_ORDER.compare(other, reservation) < 0)
                .count();
        return (int) ahead + 1;
    }

    private Stock stockOf(List<Long> itemIds) {
        Map<Long, List<Copy>> byItem = copies.findByItemIdIn(itemIds).stream()
                .collect(Collectors.groupingBy(c -> c.getItem().getId()));
        boolean anyLoaned = byItem.values().stream().flatMap(List::stream)
                .anyMatch(c -> c.getState() == CopyState.LOANED);
        Map<Long, Instant> dueByCopy = anyLoaned
                ? loans.findByCopyItemIdInAndStatus(itemIds, LoanStatus.ACTIVE).stream()
                        .collect(Collectors.toMap(l -> l.getCopy().getId(), Loan::getDueAt, (a, b) -> a))
                : Map.of();
        return new Stock(byItem, dueByCopy);
    }

    /** Copies and due dates of a set of items, read with two queries (no query per row). */
    private record Stock(Map<Long, List<Copy>> copiesByItem, Map<Long, Instant> dueByCopy) {
        List<Copy> copiesOf(Long itemId) {
            return copiesByItem.getOrDefault(itemId, List.of());
        }

        Instant dueAt(Copy copy) {
            return copy.getState() == CopyState.LOANED ? dueByCopy.get(copy.getId()) : null;
        }

        CatalogEntry entry(Item item) {
            List<Copy> all = copiesOf(item.getId());
            long available = all.stream().filter(c -> c.getState() == CopyState.AVAILABLE).count();
            long total = all.stream().filter(c -> c.getState() != CopyState.WITHDRAWN).count();
            Instant earliestDue = available > 0 ? null : all.stream()
                    .map(this::dueAt).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
            return new CatalogEntry(item.getId(), item.getTitle(), item.getAuthor(), item.getIsbn(),
                    item.getCategory(), available, total, earliestDue);
        }
    }
}
