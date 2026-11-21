package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.group35.library.domain.BorrowingLimitExceededException;
import com.group35.library.domain.ConcurrentLoanException;
import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyNotAvailableException;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.InvalidStateTransitionException;
import com.group35.library.domain.Item;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.Member;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.Role;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * BR-08 end to end: real Spring context, Flyway schema on H2, two threads calling the real services in
 * their own transactions, released together by a start gate. Each scenario runs {@value #ROUNDS} rounds;
 * one bad round fails the test.
 *
 * <p>The borrowing limit is set explicitly here ({@link #LIMIT}, mocked policy) instead of relying on the
 * production default, so the scenarios keep their meaning when the limit rules change (CR-01).
 */
@SpringBootTest
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false"})
class LoanConcurrencyIT {

    static final int ROUNDS = 20;
    static final int LIMIT = 3;

    @MockBean BorrowingLimitPolicy limitPolicy;

    @Autowired LoanService loanService;
    @Autowired ReservationService reservationService;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;
    @Autowired LoanRepository loans;
    @Autowired ReservationRepository reservations;
    @Autowired PlatformTransactionManager txManager;

    TransactionTemplate tx;
    ExecutorService pool;
    int seq;

    @BeforeEach
    void setUp() {
        when(limitPolicy.maxActiveLoans(any())).thenReturn(LIMIT);
        tx = new TransactionTemplate(txManager);
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void cleanUp() {
        pool.shutdownNow();
        deleteAll();
    }

    private void deleteAll() {
        tx.executeWithoutResult(s -> {
            reservations.deleteAllInBatch();
            loans.deleteAllInBatch();
            copies.deleteAllInBatch();
            items.deleteAllInBatch();
            members.deleteAllInBatch();
        });
    }

    // ---- data (committed in its own transaction, so both racing threads see it) ------------

    private Item newItem() {
        return tx.execute(s -> items.save(new Item("97800" + (++seq), "Concurrency " + seq, "Author", "Test", 2024)));
    }

    private Copy newCopy(Item item) {
        return tx.execute(s -> copies.save(new Copy("RACE-" + (++seq), item)));
    }

    private Member newMember() {
        return tx.execute(s -> members.save(new Member("racer" + (++seq), "{noop}x", "Synthetic Racer " + seq,
                MemberCategory.STUDENT, Role.MEMBER)));
    }

    // ---- the race ---------------------------------------------------------------------------

    record Outcome(Object result, Throwable error) {
        boolean succeeded() { return error == null; }
    }

    /** Runs both calls on two threads released by one start gate and waits for both outcomes. */
    private List<Outcome> race(Callable<?> first, Callable<?> second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Outcome>> futures = new ArrayList<>();
        for (Callable<?> call : List.of(first, second)) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    return new Outcome(call.call(), null);
                } catch (Exception e) {
                    return new Outcome(null, e);
                }
            }));
        }
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        List<Outcome> outcomes = new ArrayList<>();
        for (Future<Outcome> f : futures) {
            outcomes.add(f.get(20, TimeUnit.SECONDS)); // a deadlock would surface here or as a lock-timeout error
        }
        return outcomes;
    }

    private long activeLoansOfCopy(long copyId) {
        return loans.findAll().stream()
                .filter(l -> l.getCopy().getId() == copyId && l.getStatus() == LoanStatus.ACTIVE)
                .count();
    }

    private static Throwable loserError(List<Outcome> outcomes) {
        return outcomes.stream().filter(o -> !o.succeeded()).findFirst().orElseThrow().error();
    }

    // ---- BR-08 a / b ------------------------------------------------------------------------

    @Test
    @DisplayName("BR-08a (SR-10): same copy, two members, two threads -> exactly one loan; loser gets an SRS message")
    void sameCopyRaceCreatesExactlyOneLoan() throws Exception {
        int justLent = 0;
        int alreadyLoaned = 0;
        for (int round = 1; round <= ROUNDS; round++) {
            Copy copy = newCopy(newItem());
            Member a = newMember();
            Member b = newMember();

            List<Outcome> outcomes = race(() -> loanService.borrow(copy.getId(), a.getId()),
                                          () -> loanService.borrow(copy.getId(), b.getId()));

            String ctx = "round " + round + ": " + outcomes;
            assertThat(outcomes.stream().filter(Outcome::succeeded).count()).as(ctx).isEqualTo(1);
            Throwable loser = loserError(outcomes);
            // SRS S-03: the loser that read the copy before the winner committed gets the SR-10 sentence;
            // one that arrived after the commit reads LOANED and gets the BR-01 sentence. Same outcome.
            if (loser instanceof ConcurrentLoanException) {
                assertThat(loser).as(ctx).hasMessage("Copy was just lent by another desk.");
                justLent++;
            } else {
                assertThat(loser).as(ctx).isInstanceOf(CopyNotAvailableException.class)
                        .hasMessageMatching("This copy is on loan, due back on \\d{2}\\.\\d{2}\\.\\d{4}\\.");
                alreadyLoaned++;
            }
            assertThat(copies.findById(copy.getId()).orElseThrow().getState()).as(ctx).isEqualTo(CopyState.LOANED);
            assertThat(activeLoansOfCopy(copy.getId())).as(ctx).isEqualTo(1);
            deleteAll();
        }
        // review PR-LIB-13 C-07: show which loser path the rounds exercised
        System.out.printf("BR-08a loser paths over %d rounds: 'just lent by another desk' = %d, 'on loan' = %d%n",
                ROUNDS, justLent, alreadyLoaned);
    }

    @Test
    @DisplayName("BR-08b (SR-19, SRS criterion): limit 3, 2 loans, copies of two items in parallel -> 3 loans, loser rejected")
    void sameMemberRaceNeverExceedsLimit() throws Exception {
        for (int round = 1; round <= ROUNDS; round++) {
            Member m = newMember();
            loanService.borrow(newCopy(newItem()).getId(), m.getId());   // 2 existing ACTIVE loans
            loanService.borrow(newCopy(newItem()).getId(), m.getId());
            Copy a = newCopy(newItem());                                // A and B: different items
            Copy b = newCopy(newItem());

            List<Outcome> outcomes = race(() -> loanService.borrow(a.getId(), m.getId()),
                                          () -> loanService.borrow(b.getId(), m.getId()));

            String ctx = "round " + round + ": " + outcomes;
            assertThat(loans.countByMemberIdAndStatus(m.getId(), LoanStatus.ACTIVE)).as(ctx).isEqualTo(3);
            assertThat(outcomes.stream().filter(Outcome::succeeded).count()).as(ctx).isEqualTo(1);
            assertThat(loserError(outcomes)).as(ctx).isInstanceOf(BorrowingLimitExceededException.class)
                    .hasMessage("Member already has 3 items on loan (limit 3).");
            Copy rejected = outcomes.get(0).succeeded() ? b : a;
            assertThat(copies.findById(rejected.getId()).orElseThrow().getState())
                    .as(ctx + " - rejected copy unchanged").isEqualTo(CopyState.AVAILABLE);
            assertThat(activeLoansOfCopy(rejected.getId())).as(ctx).isZero();
            deleteAll();
        }
    }

    // ---- BR-08 c: pickup of a RESERVED copy vs. a queue operation on the same hold (PR-LIB-24 C-01) ----

    /** Item with one copy RESERVED for holder M (READY hold R) and an eligible waiter N (WAITING R2). */
    record Hold(Item item, Copy copy, Member holder, Member waiter, Reservation ready, Reservation waiting) { }

    private Hold newHold(Instant holdUntil) {
        Item item = newItem();
        Member holder = newMember();
        Member waiter = newMember();
        return tx.execute(s -> {
            Copy copy = new Copy("RACE-" + (++seq), item);
            copy.setState(CopyState.RESERVED);
            copies.save(copy);
            Instant now = Instant.now();
            Reservation ready = new Reservation(item, holder, now.minus(Duration.ofDays(2)));
            ready.setStatus(ReservationStatus.READY);
            ready.setAssignedCopy(copy);
            ready.setHoldUntil(holdUntil);
            reservations.save(ready);
            Reservation waiting = reservations.save(new Reservation(item, waiter, now.minus(Duration.ofDays(1))));
            return new Hold(item, copy, holder, waiter, ready, waiting);
        });
    }

    private Reservation reload(Reservation r) {
        return reservations.findById(r.getId()).orElseThrow();
    }

    /** SR-20 invariant: RESERVED copy <-> exactly one READY reservation pointing to it, both ways. */
    private void assertNoStuckHold(Hold h, String ctx) {
        List<Reservation> ready = reservations.findByStatus(ReservationStatus.READY).stream()
                .filter(r -> r.getItem().getId().equals(h.item().getId())).toList();
        Copy copy = copies.findById(h.copy().getId()).orElseThrow();
        for (Reservation r : ready) {
            assertThat(r.getAssignedCopy().getId()).as(ctx).isEqualTo(copy.getId());
            assertThat(copy.getState()).as(ctx + " - READY reservation " + r.getId() + " must hold a RESERVED copy")
                    .isEqualTo(CopyState.RESERVED);
        }
        if (copy.getState() == CopyState.RESERVED) {
            assertThat(ready).as(ctx + " - RESERVED copy needs exactly one READY reservation").hasSize(1);
        }
    }

    @Test
    @DisplayName("BR-08c: pickup vs. hold expiry of the same hold -> exactly one wins, no deadlock, no stuck hold")
    void pickupVersusExpiry() throws Exception {
        ListAppender<ILoggingEvent> expiryLog = attachLog(ReservationService.class);
        try {
            for (int round = 1; round <= ROUNDS; round++) {
                expiryLog.list.clear();
                Hold h = newHold(Instant.now().minus(Duration.ofMinutes(1)));   // expired, not yet processed

                List<Outcome> outcomes = race(() -> loanService.borrow(h.copy().getId(), h.holder().getId()),
                                              () -> reservationService.expireHolds());

                String ctx = "round " + round + ": " + outcomes + " log=" + expiryLog.list;
                Outcome borrow = outcomes.get(0);
                int expired = (Integer) outcomes.get(1).result();
                assertThat(expiryLog.list).as(ctx + " - expiry must not fail (lock timeout, deadlock, version)")
                        .noneMatch(e -> e.getLevel() == Level.WARN);
                assertThat(borrow.succeeded() ^ expired == 1).as(ctx + " - exactly one outcome").isTrue();
                if (borrow.succeeded()) {
                    assertThat(reload(h.ready()).getStatus()).as(ctx).isEqualTo(ReservationStatus.FULFILLED);
                    assertThat(reload(h.waiting()).getStatus()).as(ctx).isEqualTo(ReservationStatus.WAITING);
                    assertThat(copies.findById(h.copy().getId()).orElseThrow().getState()).as(ctx)
                            .isEqualTo(CopyState.LOANED);
                } else {
                    assertThat(borrow.error()).as(ctx).isInstanceOf(CopyNotAvailableException.class)
                            .hasMessage("This copy is held for another member.");
                    assertThat(reload(h.ready()).getStatus()).as(ctx).isEqualTo(ReservationStatus.EXPIRED);
                    assertThat(reload(h.waiting()).getStatus()).as(ctx).isEqualTo(ReservationStatus.READY);
                }
                assertThat(activeLoansOfCopy(h.copy().getId())).as(ctx).isEqualTo(borrow.succeeded() ? 1 : 0);
                assertNoStuckHold(h, ctx);
                deleteAll();
            }
        } finally {
            detachLog(ReservationService.class, expiryLog);
        }
    }

    @Test
    @DisplayName("BR-08c: pickup vs. cancel of the same hold -> exactly one wins, no deadlock, no stuck hold")
    void pickupVersusCancel() throws Exception {
        for (int round = 1; round <= ROUNDS; round++) {
            Hold h = newHold(Instant.now().plus(Duration.ofDays(1)));

            List<Outcome> outcomes = race(() -> loanService.borrow(h.copy().getId(), h.holder().getId()),
                                          () -> reservationService.cancel(h.ready().getId(), h.holder().getId()));

            String ctx = "round " + round + ": " + outcomes;
            Outcome borrow = outcomes.get(0);
            Outcome cancel = outcomes.get(1);
            assertThat(borrow.succeeded() ^ cancel.succeeded()).as(ctx + " - exactly one outcome").isTrue();
            if (borrow.succeeded()) {
                assertThat(cancel.error()).as(ctx).isInstanceOf(InvalidStateTransitionException.class);
                assertThat(reload(h.ready()).getStatus()).as(ctx).isEqualTo(ReservationStatus.FULFILLED);
                assertThat(reload(h.waiting()).getStatus()).as(ctx).isEqualTo(ReservationStatus.WAITING);
                assertThat(copies.findById(h.copy().getId()).orElseThrow().getState()).as(ctx)
                        .isEqualTo(CopyState.LOANED);
            } else {
                assertThat(borrow.error()).as(ctx).isInstanceOf(CopyNotAvailableException.class)
                        .hasMessage("This copy is held for another member.");
                assertThat(reload(h.ready()).getStatus()).as(ctx).isEqualTo(ReservationStatus.CANCELLED);
                assertThat(reload(h.waiting()).getStatus()).as(ctx).isEqualTo(ReservationStatus.READY);
            }
            assertThat(activeLoansOfCopy(h.copy().getId())).as(ctx).isEqualTo(borrow.succeeded() ? 1 : 0);
            assertNoStuckHold(h, ctx);
            deleteAll();
        }
    }

    private static ListAppender<ILoggingEvent> attachLog(Class<?> type) {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(type)).addAppender(appender);
        return appender;
    }

    private static void detachLog(Class<?> type, ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(type)).detachAppender(appender);
    }
}
