package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.group35.library.domain.CopyState;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.Role;
import com.group35.library.domain.WithdrawalReason;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

/**
 * LIB-27 (review PR-LIB-22 re-review RR-01): the Flyway schema itself rejects state values outside the
 * domain enums and impossible state combinations. Plain SQL through {@link JdbcTemplate}, so the JPA
 * enum mapping cannot hide a missing constraint. Each test runs in a transaction that is rolled back.
 */
@SpringBootTest
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false"})
@Transactional
class SchemaConstraintsIT {

    private static final Timestamp T0 = Timestamp.from(Instant.parse("2026-11-01T09:00:00Z"));
    private static final Timestamp T1 = Timestamp.from(Instant.parse("2026-11-15T09:00:00Z"));
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired JdbcTemplate jdbc;

    private long itemId;
    private long memberId;
    private long copyId;

    @BeforeEach
    void baseRows() {
        itemId = item();
        memberId = member(MemberCategory.STUDENT.name(), Role.MEMBER.name());
        copyId = copy(CopyState.RESERVED.name(), null);
    }

    // ---- helpers: each returns the generated id ------------------------------------------------

    private long id(String table, String keyColumn, String key) {
        return jdbc.queryForObject("select id from " + table + " where " + keyColumn + " = ?", Long.class, key);
    }

    private long item() {
        String isbn = "97899900" + String.format("%05d", SEQ.incrementAndGet());
        jdbc.update("insert into items (isbn, title, author, category) values (?, 'Schema IT', 'Author', 'Testing')", isbn);
        return id("items", "isbn", isbn);
    }

    private long member(String category, String role) {
        String username = "schema-it-" + SEQ.incrementAndGet();
        jdbc.update("insert into members (username, password_hash, full_name, category, role) values (?, '{noop}x', ?, ?, ?)",
                username, username, category, role);
        return id("members", "username", username);
    }

    private long copy(String state, String withdrawalReason) {
        String barcode = "SCH-" + SEQ.incrementAndGet();
        jdbc.update("insert into copies (barcode, item_id, state, withdrawal_reason) values (?, ?, ?, ?)",
                barcode, itemId, state, withdrawalReason);
        return id("copies", "barcode", barcode);
    }

    private void loan(String status, Timestamp returnedAt) {
        jdbc.update("insert into loans (copy_id, member_id, loaned_at, due_at, returned_at, status) values (?, ?, ?, ?, ?, ?)",
                copyId, memberId, T0, T1, returnedAt, status);
    }

    private void reservation(String status, Long assignedCopyId, Timestamp holdUntil) {
        jdbc.update("insert into reservations (item_id, member_id, created_at, status, assigned_copy_id, hold_until) "
                + "values (?, ?, ?, ?, ?, ?)", itemId, memberId, T0, status, assignedCopyId, holdUntil);
    }

    // ---- values outside the enums ----------------------------------------------------------------

    @Test
    @DisplayName("LIB-27: copies.state outside CopyState is rejected")
    void unknownCopyStateRejected() {
        assertThatThrownBy(() -> copy("LOST", null)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("LIB-27: copies.withdrawal_reason outside WithdrawalReason is rejected")
    void unknownWithdrawalReasonRejected() {
        assertThatThrownBy(() -> copy(CopyState.WITHDRAWN.name(), "X")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("LIB-27: loans.status outside LoanStatus is rejected")
    void unknownLoanStatusRejected() {
        assertThatThrownBy(() -> loan("X", null)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("LIB-27: reservations.status outside ReservationStatus is rejected")
    void unknownReservationStatusRejected() {
        assertThatThrownBy(() -> reservation("X", null, null)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("LIB-27: members.category outside MemberCategory is rejected")
    void unknownMemberCategoryRejected() {
        assertThatThrownBy(() -> member("X", Role.MEMBER.name())).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("LIB-27: members.role outside Role is rejected")
    void unknownMemberRoleRejected() {
        assertThatThrownBy(() -> member(MemberCategory.STUDENT.name(), "X")).isInstanceOf(DataIntegrityViolationException.class);
    }

    // ---- inconsistent combinations --------------------------------------------------------------

    @Test
    @DisplayName("LIB-27 / BR-07: a READY reservation without an assigned copy is rejected")
    void readyWithoutAssignedCopyRejected() {
        assertThatThrownBy(() -> reservation(ReservationStatus.READY.name(), null, T1))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("LIB-27 / BR-07: a READY reservation without hold_until is rejected (it would never expire)")
    void readyWithoutHoldUntilRejected() {
        assertThatThrownBy(() -> reservation(ReservationStatus.READY.name(), copyId, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("LIB-27 / BR-09: a WITHDRAWN copy without withdrawal_reason is rejected")
    void withdrawnWithoutReasonRejected() {
        assertThatThrownBy(() -> copy(CopyState.WITHDRAWN.name(), null)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("LIB-27 / BR-11: a RETURNED loan without returned_at is rejected")
    void returnedWithoutReturnedAtRejected() {
        assertThatThrownBy(() -> loan(LoanStatus.RETURNED.name(), null)).isInstanceOf(DataIntegrityViolationException.class);
    }

    // ---- positive case: every enum value and every valid combination still inserts -------------

    @Test
    @DisplayName("LIB-27: every enum value and the valid combinations written by the services insert")
    void validRowsInsert() {
        assertThatCode(() -> {
            for (CopyState s : CopyState.values()) {
                if (s == CopyState.WITHDRAWN) {
                    for (WithdrawalReason reason : WithdrawalReason.values()) {
                        copy(s.name(), reason.name());
                    }
                } else {
                    copy(s.name(), null);
                }
            }
            for (MemberCategory c : MemberCategory.values()) {
                for (Role r : Role.values()) {
                    member(c.name(), r.name());
                }
            }
            loan(LoanStatus.ACTIVE.name(), null);                              // LoanService: new Loan
            loan(LoanStatus.RETURNED.name(), T1);                              // Loan.markReturned
            reservation(ReservationStatus.WAITING.name(), null, null);        // ReservationService.reserve
            reservation(ReservationStatus.READY.name(), copyId, T1);          // CopyAllocator.allocate
            for (ReservationStatus s : new ReservationStatus[] {
                    ReservationStatus.FULFILLED, ReservationStatus.CANCELLED, ReservationStatus.EXPIRED}) {
                reservation(s.name(), copyId, T1);                             // closed after READY: copy/holdUntil kept
                reservation(s.name(), null, null);                             // closed while WAITING
            }
        }).doesNotThrowAnyException();
        assertThat(jdbc.queryForObject("select count(*) from reservations where item_id = ?", Long.class, itemId))
                .isEqualTo(8L);
    }
}
