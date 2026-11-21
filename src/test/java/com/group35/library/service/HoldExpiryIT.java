package com.group35.library.service;

import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.Item;
import com.group35.library.domain.Member;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.Role;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;

/**
 * BR-07 failure isolation (review PR-LIB-22 C-01): one broken READY hold must not stop the other
 * expired holds from expiring. Real Spring context, Flyway schema on H2, real transactions.
 * The rows created here are deleted again after the test (review PR-LIB-20 C-08).
 */
@SpringBootTest
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false"})
class HoldExpiryIT {

    static final Instant NOW = Instant.parse("2026-11-02T09:00:00Z");

    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired ReservationService reservationService;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;
    @Autowired ReservationRepository reservations;
    /** Real allocator; one test makes it fail for one copy only (LIB-27: the DB no longer admits a broken READY row). */
    @SpyBean CopyAllocator allocator;

    private final List<Reservation> createdReservations = new ArrayList<>();
    private final List<Copy> createdCopies = new ArrayList<>();
    private final List<Member> createdMembers = new ArrayList<>();
    private final List<Item> createdItems = new ArrayList<>();

    @AfterEach
    void deleteCreatedRows() {
        // by id: the saved instances are stale (versioned copies) once the service has changed the rows
        reservations.deleteAllById(createdReservations.stream().map(Reservation::getId).toList());
        copies.deleteAllById(createdCopies.stream().map(Copy::getId).toList());
        members.deleteAllById(createdMembers.stream().map(Member::getId).toList());
        items.deleteAllById(createdItems.stream().map(Item::getId).toList());
    }

    private Item item(String isbn) {
        Item item = items.save(new Item(isbn, "Expiry " + isbn, "Author", "Testing", 2024));
        createdItems.add(item);
        return item;
    }

    private Member member(String username) {
        Member m = members.save(new Member(username, "{noop}x", username, MemberCategory.STUDENT, Role.MEMBER));
        createdMembers.add(m);
        return m;
    }

    private Copy reservedCopy(String barcode, Item item) {
        Copy copy = new Copy(barcode, item);
        copy.setState(CopyState.RESERVED);
        copy = copies.save(copy);
        createdCopies.add(copy);
        return copy;
    }

    private Reservation readyHold(Item item, Member member, Copy copy, Instant holdUntil) {
        Reservation r = new Reservation(item, member, NOW.minus(Duration.ofDays(5)));
        r.setStatus(ReservationStatus.READY);
        r.setAssignedCopy(copy);
        r.setHoldUntil(holdUntil);
        r = reservations.save(r);
        createdReservations.add(r);
        return r;
    }

    private Reservation waiting(Item item, Member member, Instant createdAt) {
        Reservation r = reservations.save(new Reservation(item, member, createdAt));
        createdReservations.add(r);
        return r;
    }

    private Reservation reload(Reservation r) {
        return reservations.findById(r.getId()).orElseThrow();
    }

    private Copy reload(Copy c) {
        return copies.findById(c.getId()).orElseThrow();
    }

    @Test
    @DisplayName("BR-07 IT: a hold whose expiry fails is rolled back and skipped; the other expired hold still expires")
    void brokenHoldDoesNotStopOtherHoldsFromExpiring() {
        // Item ids ascend in creation order, so the healthy hold is processed before the broken one.
        Item healthyItem = item("9789990002201");
        Copy healthyCopy = reservedCopy("EXP-2201", healthyItem);
        Reservation healthy = readyHold(healthyItem, member("exp-healthy"), healthyCopy, NOW.minus(Duration.ofHours(1)));
        Item brokenItem = item("9789990002202");
        Copy brokenCopy = reservedCopy("EXP-2202", brokenItem);
        Reservation broken = readyHold(brokenItem, member("exp-broken"), brokenCopy, NOW.minus(Duration.ofHours(1)));
        // LIB-27: since V3 a READY row without an assigned copy cannot be stored (chk_reservations_ready_hold),
        // so the per-hold failure (review PR-LIB-22 C-01) is injected into the allocation of the broken hold's copy.
        doThrow(new IllegalStateException("injected allocation failure"))
                .when(allocator).allocate(argThat(c -> c != null && brokenCopy.getId().equals(c.getId())));

        int[] expired = {-1};
        Throwable thrown = catchThrowable(() -> expired[0] = reservationService.expireHolds());

        Reservation healthyAfter = reservations.findById(healthy.getId()).orElseThrow();
        Reservation brokenAfter = reservations.findById(broken.getId()).orElseThrow();
        Copy healthyCopyAfter = copies.findById(healthyCopy.getId()).orElseThrow();
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(thrown).as("expireHolds() must not abort because of one broken hold").isNull();
        softly.assertThat(healthyAfter.getStatus()).as("healthy expired hold in DB").isEqualTo(ReservationStatus.EXPIRED);
        softly.assertThat(healthyCopyAfter.getState()).as("healthy hold's copy in DB (no waiter)").isEqualTo(CopyState.AVAILABLE);
        softly.assertThat(expired[0]).as("number of holds expired").isEqualTo(1);
        softly.assertThat(brokenAfter.getStatus()).as("broken hold is left for a librarian to fix").isEqualTo(ReservationStatus.READY);
        softly.assertThat(reload(brokenCopy).getState()).as("broken hold's copy, rolled back").isEqualTo(CopyState.RESERVED);
        softly.assertAll();
    }

    // Characterization tests (already green when written): review PR-LIB-22 C-04 and PR-LIB-23 C-02.

    @Test
    @DisplayName("BR-07 IT: the expired holder is still eligible, but the copy goes to the next WAITING member; the expired row stays EXPIRED")
    void expiredHoldIsNotRequeued() {
        Item item = item("9789990002203");
        Copy copy = reservedCopy("EXP-2203", item);
        Reservation expired = readyHold(item, member("exp-holder"), copy, NOW.minusSeconds(1));
        Reservation next = waiting(item, member("exp-next"), NOW.minus(Duration.ofDays(1)));

        int count = reservationService.expireHolds();

        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(count).as("number expired").isEqualTo(1);
        softly.assertThat(reload(expired).getStatus()).as("expired hold in DB").isEqualTo(ReservationStatus.EXPIRED);
        softly.assertThat(reload(next).getStatus()).as("next waiter in DB").isEqualTo(ReservationStatus.READY);
        softly.assertThat(reload(next).getAssignedCopy().getId()).as("next waiter's copy").isEqualTo(copy.getId());
        softly.assertThat(reload(next).getHoldUntil()).as("next waiter's holdUntil").isEqualTo(NOW.plus(Duration.ofHours(48))); // CR-02
        softly.assertThat(reload(copy).getState()).as("copy in DB").isEqualTo(CopyState.RESERVED);
        softly.assertAll();
    }

    @Test
    @DisplayName("BR-07 IT: two expired holds on one item in one run give the two copies to two different waiters")
    void twoExpiredHoldsOnOneItemGoToDifferentWaiters() {
        Item item = item("9789990002204");
        Copy first = reservedCopy("EXP-2204-A", item);
        Copy second = reservedCopy("EXP-2204-B", item);
        Reservation holdA = readyHold(item, member("exp-ha"), first, NOW.minus(Duration.ofHours(2)));
        Reservation holdB = readyHold(item, member("exp-hb"), second, NOW.minus(Duration.ofHours(1)));
        Reservation oldest = waiting(item, member("exp-w1"), NOW.minus(Duration.ofDays(2)));
        Reservation younger = waiting(item, member("exp-w2"), NOW.minus(Duration.ofDays(1)));

        int count = reservationService.expireHolds();

        Reservation oldestAfter = reload(oldest);
        Reservation youngerAfter = reload(younger);
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(count).as("number expired").isEqualTo(2);
        softly.assertThat(reload(holdA).getStatus()).isEqualTo(ReservationStatus.EXPIRED);
        softly.assertThat(reload(holdB).getStatus()).isEqualTo(ReservationStatus.EXPIRED);
        softly.assertThat(oldestAfter.getStatus()).as("oldest waiter").isEqualTo(ReservationStatus.READY);
        softly.assertThat(youngerAfter.getStatus()).as("younger waiter").isEqualTo(ReservationStatus.READY);
        softly.assertThat(oldestAfter.getAssignedCopy()).as("oldest waiter's copy").isNotNull();
        softly.assertThat(youngerAfter.getAssignedCopy()).as("younger waiter's copy").isNotNull();
        if (oldestAfter.getAssignedCopy() != null && youngerAfter.getAssignedCopy() != null) {
            softly.assertThat(oldestAfter.getAssignedCopy().getId()).as("one copy per waiter")
                    .isNotEqualTo(youngerAfter.getAssignedCopy().getId());
        }
        softly.assertThat(reload(first).getState()).isEqualTo(CopyState.RESERVED);
        softly.assertThat(reload(second).getState()).isEqualTo(CopyState.RESERVED);
        softly.assertAll();
    }

    @Test
    @DisplayName("BR-10 IT: cancelling a READY hold with no other waiter makes the copy AVAILABLE; the row is CANCELLED, holdUntil unchanged")
    void cancelReadyWithoutWaiterReleasesCopyInDatabase() {
        Item item = item("9789990002205");
        Copy copy = reservedCopy("EXP-2205", item);
        Member owner = member("exp-owner");
        Instant holdUntil = NOW.plus(Duration.ofDays(2));
        Reservation hold = readyHold(item, owner, copy, holdUntil);

        reservationService.cancel(hold.getId(), owner.getId());

        Reservation after = reload(hold);
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(after.getStatus()).as("cancelled row in DB").isEqualTo(ReservationStatus.CANCELLED);
        softly.assertThat(after.getHoldUntil()).as("no new holdUntil").isEqualTo(holdUntil);
        softly.assertThat(reload(copy).getState()).as("copy in DB").isEqualTo(CopyState.AVAILABLE);
        softly.assertAll();
    }
}
