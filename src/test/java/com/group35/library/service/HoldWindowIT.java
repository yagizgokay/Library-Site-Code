package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.Item;
import com.group35.library.domain.Loan;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;

/**
 * CR-02 (D2-04, RC-32): pickup window of 2 calendar days, holdUntil = allocation time + 48 h.
 *
 * <p>Real Spring context with the <b>shipped configuration</b>: {@code library.hold-days} is deliberately
 * not overridden here (nor in {@code src/test/resources/application.properties}), so these tests prove
 * the value in {@code application.yml}, not a value chosen by the test. Only the clock is replaced, by a
 * clock the test can move forward. Rows created here are deleted again after each test.
 */
@SpringBootTest
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false"})
class HoldWindowIT {

    static final Instant T0 = Instant.parse("2026-11-02T09:00:00Z");

    /** A Clock the test can set; business code reads time only from the Clock bean (ClockConfig). */
    static final class MutableClock extends Clock {
        private volatile Instant now = T0;

        void set(Instant instant) { this.now = instant; }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return now; }
    }

    @TestConfiguration
    static class MovableClock {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
        }
    }

    @Autowired MutableClock clock;
    @Autowired ReturnService returnService;
    @Autowired ReservationService reservationService;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;
    @Autowired LoanRepository loans;
    @Autowired ReservationRepository reservations;

    private final List<Reservation> createdReservations = new ArrayList<>();
    private final List<Loan> createdLoans = new ArrayList<>();
    private final List<Copy> createdCopies = new ArrayList<>();
    private final List<Member> createdMembers = new ArrayList<>();
    private final List<Item> createdItems = new ArrayList<>();

    @BeforeEach
    void resetClock() {
        clock.set(T0);
    }

    @AfterEach
    void deleteCreatedRows() {
        reservations.deleteAllById(createdReservations.stream().map(Reservation::getId).toList());
        loans.deleteAllById(createdLoans.stream().map(Loan::getId).toList());
        copies.deleteAllById(createdCopies.stream().map(Copy::getId).toList());
        members.deleteAllById(createdMembers.stream().map(Member::getId).toList());
        items.deleteAllById(createdItems.stream().map(Item::getId).toList());
    }

    private Item item(String isbn) {
        Item item = items.save(new Item(isbn, "Window " + isbn, "Author", "Testing", 2024));
        createdItems.add(item);
        return item;
    }

    private Member member(String username) {
        Member m = members.save(new Member(username, "{noop}x", username, MemberCategory.STUDENT, Role.MEMBER));
        createdMembers.add(m);
        return m;
    }

    private Copy copy(String barcode, Item item, CopyState state) {
        Copy copy = new Copy(barcode, item);
        copy.setState(state);
        copy = copies.save(copy);
        createdCopies.add(copy);
        return copy;
    }

    private Reservation waiting(Item item, Member member, Instant createdAt) {
        Reservation r = reservations.save(new Reservation(item, member, createdAt));
        createdReservations.add(r);
        return r;
    }

    private Reservation reload(Reservation r) {
        return reservations.findById(r.getId()).orElseThrow();
    }

    /** A loaned copy of a new item with one WAITING member; returned at T0, so the waiter becomes READY. */
    private Reservation returnAtT0WithOneWaiter(String suffix) {
        Item item = item("97899900041" + suffix);
        Copy copy = copy("WIN-41" + suffix, item, CopyState.LOANED);
        Loan loan = loans.save(new Loan(copy, member("win-borrower-" + suffix),
                T0.minus(Duration.ofDays(10)), T0.plus(Duration.ofDays(4))));
        createdLoans.add(loan);
        Reservation waiter = waiting(item, member("win-waiter-" + suffix), T0.minus(Duration.ofDays(3)));
        clock.set(T0);
        returnService.returnCopy(copy.getId());
        return waiter;
    }

    @Test
    @DisplayName("CR-02 IT (a): with the shipped configuration, allocation on return sets holdUntil = returnedAt + 48 h")
    void allocationOnReturnSetsHoldUntilToPlus48hWithDefaultConfiguration() {
        Reservation waiter = returnAtT0WithOneWaiter("01");

        Reservation stored = reload(waiter);
        assertThat(stored.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(stored.getHoldUntil()).isEqualTo(T0.plus(Duration.ofHours(48)));
    }

    @Test
    @DisplayName("CR-02 IT (b): a hold allocated at T0 is still READY at T0 + 48 h exactly and EXPIRED at T0 + 48 h + 1 ns (BR-07)")
    void newWindowBoundaryValidAtPlus48hExpiredOneNanosecondLater() {
        Reservation waiter = returnAtT0WithOneWaiter("02");
        Instant boundary = T0.plus(Duration.ofHours(48));

        clock.set(boundary);
        int expiredAtBoundary = reservationService.expireHolds();
        ReservationStatus statusAtBoundary = reload(waiter).getStatus();

        clock.set(boundary.plusNanos(1));
        int expiredJustAfter = reservationService.expireHolds();
        ReservationStatus statusJustAfter = reload(waiter).getStatus();

        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(expiredAtBoundary).as("holds expired at T0 + 48 h").isZero();
        softly.assertThat(statusAtBoundary).as("hold at T0 + 48 h exactly").isEqualTo(ReservationStatus.READY);
        softly.assertThat(expiredJustAfter).as("holds expired at T0 + 48 h + 1 ns").isEqualTo(1);
        softly.assertThat(statusJustAfter).as("hold at T0 + 48 h + 1 ns").isEqualTo(ReservationStatus.EXPIRED);
        softly.assertAll();
    }

    @Test
    @DisplayName("CR-02 IT (c) regression guard: a READY hold stored under the old rule (T0 + 72 h) is not shortened; still READY at T0 + 60 h, EXPIRED at T0 + 72 h + 1 ns")
    /*
     * Not RED on the pre-CR-02 code (a 72 h hold is trivially READY at + 60 h). It guards against a future
     * change that recalculates holdUntil from library.hold-days instead of using the stored value (D2-04
     * risk). The last step (review PR-LIB-41 C-03) shows the old-rule hold still expires at its own stored
     * time, so the guard would also fail if expireHolds skipped such holds forever.
     */
    void existingHoldUnderOldRuleIsNotShortened() {
        Item item = item("9789990004103");
        Copy copy = copy("WIN-4103", item, CopyState.RESERVED);
        Instant oldRuleHoldUntil = T0.plus(Duration.ofHours(72)); // allocated at T0 when the window was 3 days
        Reservation r = new Reservation(item, member("win-old-rule"), T0.minus(Duration.ofDays(5)));
        r.setStatus(ReservationStatus.READY);
        r.setAssignedCopy(copy);
        r.setHoldUntil(oldRuleHoldUntil);
        r = reservations.save(r);
        createdReservations.add(r);

        clock.set(T0.plus(Duration.ofHours(60))); // past the new 48 h window, inside the stored 72 h one
        int expired = reservationService.expireHolds();

        Reservation after = reload(r);
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(expired).as("holds expired at T0 + 60 h").isZero();
        softly.assertThat(after.getStatus()).as("old-rule hold at T0 + 60 h").isEqualTo(ReservationStatus.READY);
        softly.assertThat(after.getHoldUntil()).as("stored holdUntil is not recalculated").isEqualTo(oldRuleHoldUntil);
        softly.assertThat(copies.findById(copy.getId()).orElseThrow().getState()).as("copy").isEqualTo(CopyState.RESERVED);

        clock.set(oldRuleHoldUntil.plusNanos(1)); // just after its own stored holdUntil
        int expiredAfterStoredTime = reservationService.expireHolds();
        softly.assertThat(expiredAfterStoredTime).as("holds expired at T0 + 72 h + 1 ns").isEqualTo(1);
        softly.assertThat(reload(r).getStatus()).as("old-rule hold at T0 + 72 h + 1 ns").isEqualTo(ReservationStatus.EXPIRED);
        softly.assertAll();
    }
}
