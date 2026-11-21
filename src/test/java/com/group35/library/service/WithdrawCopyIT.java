package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.InvalidStateTransitionException;
import com.group35.library.domain.Item;
import com.group35.library.domain.Member;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.Role;
import com.group35.library.domain.WithdrawalReason;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * BR-09 end to end (SRS SR-11, SR-12): real Spring context, Flyway V1 + V2 on H2, real transactions.
 * Reads the V2 columns back with plain SQL so the test fails if the mapping or the migration is wrong.
 * Rows created here are deleted afterwards (the in-memory H2 is shared by cached contexts).
 */
@SpringBootTest
@TestPropertySource(properties = "library.seed=false")
class WithdrawCopyIT {

    static final Instant T0 = Instant.parse("2026-11-01T09:00:00Z");

    @Autowired CopyAdminService service;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;
    @Autowired ReservationRepository reservations;
    @Autowired JdbcTemplate jdbc;

    private final List<Reservation> createdReservations = new ArrayList<>();
    private final List<Copy> createdCopies = new ArrayList<>();
    private final List<Item> createdItems = new ArrayList<>();
    private final List<Member> createdMembers = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        // by id: the copies' @Version has moved on since they were saved here
        reservations.deleteAllById(createdReservations.stream().map(Reservation::getId).toList());
        copies.deleteAllById(createdCopies.stream().map(Copy::getId).toList());
        items.deleteAllById(createdItems.stream().map(Item::getId).toList());
        members.deleteAllById(createdMembers.stream().map(Member::getId).toList());
    }

    private Item item(String isbn) {
        Item i = items.save(new Item(isbn, "Withdraw IT " + isbn, "Author", "Testing", 2020));
        createdItems.add(i);
        return i;
    }

    private Copy copy(String barcode, Item item, CopyState state) {
        Copy c = new Copy(barcode, item);
        c.setState(state);
        c = copies.save(c);
        createdCopies.add(c);
        return c;
    }

    /** LIB-27: a WITHDRAWN copy always has a reason (CHECK chk_copies_withdrawn_reason, V3). */
    private Copy withdrawnCopy(String barcode, Item item, WithdrawalReason reason) {
        Copy c = new Copy(barcode, item);
        c.setState(CopyState.WITHDRAWN);
        c.setWithdrawalReason(reason);
        c = copies.save(c);
        createdCopies.add(c);
        return c;
    }

    private Member member(String username) {
        Member m = members.save(new Member(username, "{noop}x", username, MemberCategory.STUDENT, Role.MEMBER));
        createdMembers.add(m);
        return m;
    }

    private Reservation reservation(Item item, Member member, long daysAgo, ReservationStatus status) {
        Reservation r = new Reservation(item, member, T0.minus(Duration.ofDays(daysAgo)));
        r.setStatus(status);
        r = reservations.save(r);
        createdReservations.add(r);
        return r;
    }

    private String column(String sql, long id) {
        return jdbc.queryForObject(sql, String.class, id);
    }

    @Test
    @DisplayName("BR-09 IT: withdrawing the last copy stores the reason and cancels WAITING reservations with 'title withdrawn'")
    void withdrawingLastCopyPersistsReasonAndCancelsWaiters() {
        Item item = item("9789990003101");
        // AVAILABLE copy with WAITING reservations: possible when no waiter was eligible at return (SRS SR-06, AS-18).
        Copy last = copy("IT-3101", item, CopyState.AVAILABLE);
        withdrawnCopy("IT-3102", item, WithdrawalReason.OUTDATED);
        Reservation w1 = reservation(item, member("it-w-1"), 5, ReservationStatus.WAITING);
        Reservation w2 = reservation(item, member("it-w-2"), 2, ReservationStatus.WAITING);
        Reservation expired = reservation(item, member("it-w-3"), 9, ReservationStatus.EXPIRED);

        service.withdraw(last.getId(), WithdrawalReason.LOST);

        assertThat(copies.findById(last.getId()).orElseThrow().getState()).isEqualTo(CopyState.WITHDRAWN);
        assertThat(column("select withdrawal_reason from copies where id = ?", last.getId())).isEqualTo("LOST");
        for (Reservation w : List.of(w1, w2)) {
            assertThat(reservations.findById(w.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.CANCELLED);
            assertThat(column("select cancel_reason from reservations where id = ?", w.getId())).isEqualTo("title withdrawn");
        }
        assertThat(reservations.findById(expired.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(column("select cancel_reason from reservations where id = ?", expired.getId())).isNull();
    }

    @Test
    @DisplayName("BR-09 IT: withdrawing one of two copies keeps WAITING reservations")
    void withdrawingOneOfTwoCopiesKeepsWaiters() {
        Item item = item("9789990003111");
        Copy shelf = copy("IT-3111", item, CopyState.AVAILABLE);
        copy("IT-3112", item, CopyState.LOANED);
        Reservation w = reservation(item, member("it-w-11"), 3, ReservationStatus.WAITING);

        service.withdraw(shelf.getId(), WithdrawalReason.DAMAGED);

        assertThat(column("select withdrawal_reason from copies where id = ?", shelf.getId())).isEqualTo("DAMAGED");
        assertThat(reservations.findById(w.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.WAITING);
        assertThat(column("select cancel_reason from reservations where id = ?", w.getId())).isNull();
    }

    @Test
    @DisplayName("BR-09 IT: withdrawing a LOANED copy is rejected and the database is unchanged")
    void loanedCopyRejectedAndDatabaseUnchanged() {
        Item item = item("9789990003121");
        Copy loaned = copy("IT-3121", item, CopyState.LOANED);
        Reservation w = reservation(item, member("it-w-21"), 1, ReservationStatus.WAITING);

        assertThatThrownBy(() -> service.withdraw(loaned.getId(), WithdrawalReason.LOST))
                .isInstanceOf(InvalidStateTransitionException.class);

        assertThat(column("select state from copies where id = ?", loaned.getId())).isEqualTo("LOANED");
        assertThat(column("select withdrawal_reason from copies where id = ?", loaned.getId())).isNull();
        assertThat(column("select status from reservations where id = ?", w.getId())).isEqualTo("WAITING");
    }
}
