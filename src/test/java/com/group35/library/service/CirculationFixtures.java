package com.group35.library.service;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.Item;
import com.group35.library.domain.Loan;
import com.group35.library.domain.Member;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.Role;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

/** Builders for unit tests of the return / reservation services (entities have generated ids). */
final class CirculationFixtures {

    static final Instant NOW = Instant.parse("2026-11-02T09:00:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    /** The shipped {@code @DefaultValue}s of {@link LibraryProperties} (no property set), not hand-picked values. */
    static final LibraryProperties PROPS = new Binder(new MapConfigurationPropertySource())
            .bindOrCreate("library", LibraryProperties.class);
    /** CR-02 / D2-04: pickup window is 2 calendar days, holdUntil = allocation time + 48 h. */
    static final Instant HOLD_UNTIL = NOW.plus(Duration.ofHours(48));

    private CirculationFixtures() { }

    static Item item(long id) {
        Item item = new Item("978000000" + id, "Title " + id, "Author", "Category", 2020);
        ReflectionTestUtils.setField(item, "id", id);
        return item;
    }

    static Copy copy(long id, Item item, CopyState state) {
        Copy copy = new Copy("C-" + id, item);
        copy.setState(state);
        ReflectionTestUtils.setField(copy, "id", id);
        return copy;
    }

    static Member member(long id) {
        return member(id, Role.MEMBER, true);
    }

    static Member librarian(long id) {
        return member(id, Role.LIBRARIAN, true);
    }

    static Member member(long id, Role role, boolean active) {
        Member m = new Member("user" + id, "hash", "User " + id, MemberCategory.STUDENT, role);
        m.setActive(active);
        ReflectionTestUtils.setField(m, "id", id);
        return m;
    }

    static Loan activeLoan(long id, Copy copy, Member member) {
        Loan loan = new Loan(copy, member, NOW.minus(Duration.ofDays(5)), NOW.plus(Duration.ofDays(9)));
        ReflectionTestUtils.setField(loan, "id", id);
        return loan;
    }

    static Reservation waiting(long id, Item item, Member member, Instant createdAt) {
        Reservation r = new Reservation(item, member, createdAt);
        ReflectionTestUtils.setField(r, "id", id);
        return r;
    }

    static Reservation ready(long id, Item item, Member member, Copy copy, Instant holdUntil) {
        Reservation r = waiting(id, item, member, NOW.minus(Duration.ofDays(10)));
        r.setStatus(ReservationStatus.READY);
        r.setAssignedCopy(copy);
        r.setHoldUntil(holdUntil);
        return r;
    }
}
