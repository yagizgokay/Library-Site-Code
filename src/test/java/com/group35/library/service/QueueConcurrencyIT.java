package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.Item;
import com.group35.library.domain.Loan;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;

/**
 * BR-08 (review PR-LIB-5 C-02 b): two copies of the same item returned at the same moment must not
 * both be allocated to the single WAITING reservation. Real Spring context, Flyway schema on H2,
 * real transactions: each thread calls {@link ReturnService#returnCopy} in its own transaction.
 */
@SpringBootTest
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false"})
class QueueConcurrencyIT {

    static final Instant NOW = Instant.parse("2026-11-02T09:00:00Z");
    static final int ITERATIONS = 20;

    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired ReturnService returnService;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;
    @Autowired LoanRepository loans;
    @Autowired ReservationRepository reservations;

    private Member member(String username) {
        return members.save(new Member(username, "{noop}x", username, MemberCategory.STUDENT, Role.MEMBER));
    }

    private Copy loanedCopy(String barcode, Item item) {
        Copy copy = new Copy(barcode, item);
        copy.setState(CopyState.LOANED);
        return copies.save(copy);
    }

    @Test
    @DisplayName("BR-08 IT: two simultaneous returns of the same item give the one waiter exactly one copy")
    void concurrentReturnsAllocateOneCopyPerReservation() throws Exception {
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < ITERATIONS; i++) {
            String problem = raceOnce(i);
            if (problem != null) {
                violations.add("iteration " + i + ": " + problem);
            }
        }
        assertThat(violations)
                .as("%d of %d iterations broke 'one READY reservation per RESERVED copy'", violations.size(), ITERATIONS)
                .isEmpty();
    }

    /** Runs one race on fresh data; returns a description of the broken invariant, or null if it held. */
    private String raceOnce(int i) throws Exception {
        Item item = items.save(new Item(String.format("97899924%05d", i), "Race " + i, "Author", "Testing", 2024));
        Copy a = loanedCopy("RACE-" + i + "-A", item);
        Copy b = loanedCopy("RACE-" + i + "-B", item);
        Loan loanA = loans.save(new Loan(a, member("race-" + i + "-ba"), NOW.minus(Duration.ofDays(5)), NOW.plus(Duration.ofDays(9))));
        Loan loanB = loans.save(new Loan(b, member("race-" + i + "-bb"), NOW.minus(Duration.ofDays(5)), NOW.plus(Duration.ofDays(9))));
        Reservation waiter = reservations.save(new Reservation(item, member("race-" + i + "-w"), NOW.minus(Duration.ofDays(1))));

        CountDownLatch startGate = new CountDownLatch(1);
        List<Throwable> leaked = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (long copyId : new long[] {a.getId(), b.getId()}) {
                done.add(pool.submit(() -> {
                    try {
                        startGate.await();
                        returnService.returnCopy(copyId);
                    } catch (Throwable t) {
                        leaked.add(t);
                    }
                }));
            }
            startGate.countDown();
            for (Future<?> f : done) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        if (!leaked.isEmpty()) {
            return "exception leaked: " + leaked.get(0);
        }
        List<String> problems = new ArrayList<>();
        if (loans.findById(loanA.getId()).orElseThrow().getStatus() != LoanStatus.RETURNED
                || loans.findById(loanB.getId()).orElseThrow().getStatus() != LoanStatus.RETURNED) {
            problems.add("a loan is not RETURNED");
        }
        CopyState stateA = copies.findById(a.getId()).orElseThrow().getState();
        CopyState stateB = copies.findById(b.getId()).orElseThrow().getState();
        Reservation stored = reservations.findById(waiter.getId()).orElseThrow();
        Long assigned = stored.getAssignedCopy() == null ? null : stored.getAssignedCopy().getId();
        Long reservedCopy = stateA == CopyState.RESERVED ? a.getId() : stateB == CopyState.RESERVED ? b.getId() : null;
        boolean oneReservedOneAvailable = (stateA == CopyState.RESERVED && stateB == CopyState.AVAILABLE)
                || (stateA == CopyState.AVAILABLE && stateB == CopyState.RESERVED);
        if (!oneReservedOneAvailable) {
            problems.add("copies are " + stateA + "/" + stateB + " (expected one RESERVED, one AVAILABLE)");
        }
        if (stored.getStatus() != ReservationStatus.READY || assigned == null || !assigned.equals(reservedCopy)) {
            problems.add("reservation is " + stored.getStatus() + " with assignedCopy " + assigned
                    + " but RESERVED copy is " + reservedCopy);
        }
        return problems.isEmpty() ? null : String.join("; ", problems);
    }
}
