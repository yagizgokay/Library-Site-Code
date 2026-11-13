package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.group35.library.domain.BorrowingLimitExceededException;
import com.group35.library.domain.ConcurrentLoanException;
import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyNotAvailableException;
import com.group35.library.domain.CopyState;
import com.group35.library.domain.Item;
import com.group35.library.domain.Loan;
import com.group35.library.domain.LoanStatus;
import com.group35.library.domain.Member;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.MemberInactiveException;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import com.group35.library.domain.Role;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.util.ReflectionTestUtils;

/** Unit tests of {@link LoanService#borrow}: repositories mocked, Clock fixed. */
@ExtendWith(MockitoExtension.class)
class LoanServiceTest {

    static final Instant NOW = Instant.parse("2026-11-02T09:00:00Z");
    static final long COPY_ID = 7L;
    static final long MEMBER_ID = 42L;

    @Mock CopyRepository copies;
    @Mock MemberRepository members;
    @Mock LoanRepository loans;
    @Mock ReservationRepository reservations;
    @Mock BorrowingLimitPolicy limitPolicy;
    @Mock ItemQueueLock queueLock;
    @Mock EntityManager em;

    LoanService service;
    Item item;
    Member member;

    @BeforeEach
    void setUp() {
        service = new LoanService(copies, members, loans, reservations, limitPolicy,
                props(14), Clock.fixed(NOW, ZoneOffset.UTC), queueLock, em);
        item = new Item("9780000000001", "Clean Code", "R. Martin", "Software", 2008);
        ReflectionTestUtils.setField(item, "id", 1L);
        member = member(MEMBER_ID, true);
        // An eligible member by default: below the limit of 3 (BR-03 is tested in its own cases).
        lenient().when(limitPolicy.maxActiveLoans(any())).thenReturn(3);
        lenient().when(loans.save(any(Loan.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    // ---- fixtures -------------------------------------------------------------------------

    /**
     * The only place this test builds LibraryProperties (BR-04 loan period); the borrowing limit always comes
     * from the mocked policy. Bound with a {@code Binder} like {@code CirculationFixtures.PROPS} (PR-LIB-40 F-03), so
     * holdDays and limits are the shipped {@code @DefaultValue}s and the next record change does not break this call.
     */
    private static LibraryProperties props(int loanDays) {
        return new Binder(new MapConfigurationPropertySource(Map.of("library.loan-days", String.valueOf(loanDays))))
                .bindOrCreate("library", LibraryProperties.class);
    }

    private Member member(long id, boolean active) {
        Member m = new Member("user" + id, "{noop}x", "Synthetic Member " + id,
                MemberCategory.STUDENT, Role.MEMBER);
        m.setActive(active);
        ReflectionTestUtils.setField(m, "id", id);
        return m;
    }

    private Copy copy(CopyState state) {
        Copy c = new Copy("C-" + COPY_ID, item);
        c.setState(state);
        ReflectionTestUtils.setField(c, "id", COPY_ID);
        return c;
    }

    /** Stubs are lenient: a rejected request may stop before it reads every entity. */
    private Copy givenCopy(CopyState state) {
        Copy c = copy(state);
        lenient().when(copies.findById(COPY_ID)).thenReturn(Optional.of(c));
        return c;
    }

    private void givenMember(Member m) {
        lenient().when(members.findByIdForUpdate(m.getId())).thenReturn(Optional.of(m));
    }

    // ---- LIB-10 / BR-01 -------------------------------------------------------------------

    @Test
    @DisplayName("BR-01: AVAILABLE copy -> ACTIVE loan for the member, copy becomes LOANED")
    void availableCopyIsLoaned() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        givenMember(member);

        Loan loan = service.borrow(COPY_ID, MEMBER_ID);

        assertThat(loan).isNotNull();
        assertThat(loan.getStatus()).isEqualTo(LoanStatus.ACTIVE);
        assertThat(loan.getCopy()).isSameAs(copy);
        assertThat(loan.getMember()).isSameAs(member);
        assertThat(copy.getState()).isEqualTo(CopyState.LOANED);
        verify(loans).save(loan);
    }

    @Test
    @DisplayName("BR-01: LOANED copy -> CopyNotAvailableException naming the due date, nothing changes")
    void loanedCopyIsRejectedWithDueDate() {
        Copy copy = givenCopy(CopyState.LOANED);
        givenMember(member);
        Instant dueAt = Instant.parse("2026-11-10T09:00:00Z");
        Loan active = new Loan(copy, member(99L, true), dueAt.minus(Duration.ofDays(14)), dueAt);
        lenient().when(loans.findByCopyIdAndStatus(COPY_ID, LoanStatus.ACTIVE)).thenReturn(Optional.of(active));

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(CopyNotAvailableException.class)
                .hasMessage("This copy is on loan, due back on 10.11.2026.");

        assertThat(copy.getState()).isEqualTo(CopyState.LOANED);
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("BR-01: WITHDRAWN copy -> CopyNotAvailableException, no loan created")
    void withdrawnCopyIsRejected() {
        Copy copy = givenCopy(CopyState.WITHDRAWN);
        givenMember(member);

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(CopyNotAvailableException.class)
                .hasMessage("This copy is withdrawn.");

        assertThat(copy.getState()).isEqualTo(CopyState.WITHDRAWN);
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("Unknown copy -> NotFoundException, no loan created")
    void unknownCopyIsNotFound() {
        givenMember(member);
        lenient().when(copies.findById(COPY_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("No copy with id 7.");
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("Unknown member -> NotFoundException, copy unchanged")
    void unknownMemberIsNotFound() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        lenient().when(members.findByIdForUpdate(MEMBER_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("No member with id 42.");
        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("Inactive member -> MemberInactiveException, copy stays AVAILABLE")
    void inactiveMemberIsRejected() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        Member inactive = member(MEMBER_ID, false);
        givenMember(inactive);

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(MemberInactiveException.class)
                .hasMessage("Member account is inactive.");
        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("BR-01: the due date is the desk's calendar date (Europe/Istanbul), not the UTC date")
    void loanedMessageUsesDeskDate() {
        Copy copy = givenCopy(CopyState.LOANED);
        givenMember(member);
        Instant dueAt = Instant.parse("2026-11-10T22:30:00Z");   // 11.11.2026 01:30 in Istanbul
        Loan active = new Loan(copy, member(99L, true), dueAt.minus(Duration.ofDays(14)), dueAt);
        lenient().when(loans.findByCopyIdAndStatus(COPY_ID, LoanStatus.ACTIVE)).thenReturn(Optional.of(active));

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(CopyNotAvailableException.class)
                .hasMessage("This copy is on loan, due back on 11.11.2026.");
    }

    @Test
    @DisplayName("Desk entry point by barcode: unknown barcode -> 'No copy with barcode X.', nothing changes")
    void unknownBarcodeIsNotFound() {
        givenMember(member);
        lenient().when(copies.findByBarcode("C-404")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.borrowByBarcode("C-404", MEMBER_ID))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("No copy with barcode C-404.");
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("Desk entry point by barcode: AVAILABLE copy is loaned like borrow(copyId)")
    void borrowByBarcodeLendsTheCopy() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        lenient().when(copies.findByBarcode("C-7")).thenReturn(Optional.of(copy));
        givenMember(member);

        Loan loan = service.borrowByBarcode("C-7", MEMBER_ID);

        assertThat(loan.getCopy()).isSameAs(copy);
        assertThat(copy.getState()).isEqualTo(CopyState.LOANED);
    }

    // ---- LIB-11 / BR-04 due date, BR-03 limit check -----------------------------------------

    @Test
    @DisplayName("BR-04: loanedAt = Clock instant, dueAt = loanedAt + 14 days")
    void dueDateIsFourteenDaysAfterLoan() {
        givenCopy(CopyState.AVAILABLE);
        givenMember(member);

        Loan loan = service.borrow(COPY_ID, MEMBER_ID);

        assertThat(loan.getLoanedAt()).isEqualTo(NOW);
        assertThat(loan.getDueAt()).isEqualTo(Instant.parse("2026-11-16T09:00:00Z"));
    }

    @Test
    @DisplayName("BR-04 (SRS criterion): clock 2026-12-01T10:00Z -> dueAt 2026-12-15T10:00Z")
    void dueDateMatchesSrsExample() {
        LoanService atSrsClock = new LoanService(copies, members, loans, reservations, limitPolicy,
                props(14), Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC), queueLock, em);
        givenCopy(CopyState.AVAILABLE);
        givenMember(member);

        Loan loan = atSrsClock.borrow(COPY_ID, MEMBER_ID);

        assertThat(loan.getDueAt()).isEqualTo(Instant.parse("2026-12-15T10:00:00Z"));
    }

    @Test
    @DisplayName("BR-04: the loan period is library.loan-days, not a hard-coded 14")
    void loanPeriodComesFromProperties() {
        LoanService sevenDays = new LoanService(copies, members, loans, reservations, limitPolicy,
                props(7), Clock.fixed(NOW, ZoneOffset.UTC), queueLock, em);
        givenCopy(CopyState.AVAILABLE);
        givenMember(member);

        Loan loan = sevenDays.borrow(COPY_ID, MEMBER_ID);

        assertThat(Duration.between(loan.getLoanedAt(), loan.getDueAt())).isEqualTo(Duration.ofDays(7));
    }

    @Test
    @DisplayName("BR-03 boundary: 2 ACTIVE loans, limit 3 -> allowed, decided by the policy")
    void limitMinusOneIsAllowed() {
        givenCopy(CopyState.AVAILABLE);
        givenMember(member);
        when(limitPolicy.maxActiveLoans(member)).thenReturn(3);
        when(loans.countByMemberIdAndStatus(MEMBER_ID, LoanStatus.ACTIVE)).thenReturn(2L);

        Loan loan = service.borrow(COPY_ID, MEMBER_ID);

        assertThat(loan).isNotNull();
        // The decision must come from the policy and the ACTIVE count, not from "no check at all".
        verify(limitPolicy).maxActiveLoans(member);
        verify(loans).countByMemberIdAndStatus(MEMBER_ID, LoanStatus.ACTIVE);
    }

    @Test
    @DisplayName("BR-03 boundary: 3 ACTIVE loans, limit 3 -> BorrowingLimitExceededException, nothing changes")
    void atLimitIsRejected() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        givenMember(member);
        when(limitPolicy.maxActiveLoans(member)).thenReturn(3);
        when(loans.countByMemberIdAndStatus(MEMBER_ID, LoanStatus.ACTIVE)).thenReturn(3L);

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(BorrowingLimitExceededException.class)
                .hasMessage("Member already has 3 items on loan (limit 3).");
        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("BR-03 over the limit: 4 ACTIVE loans, limit 3 -> rejected, existing loans untouched")
    void overLimitIsRejectedAndLoansAreKept() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        givenMember(member);
        when(limitPolicy.maxActiveLoans(member)).thenReturn(3);
        when(loans.countByMemberIdAndStatus(MEMBER_ID, LoanStatus.ACTIVE)).thenReturn(4L);

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(BorrowingLimitExceededException.class)
                .hasMessage("Member already has 4 items on loan (limit 3).");
        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
        verify(loans, never()).save(any());
        verify(loans, never()).delete(any());
        verify(loans, never()).deleteAll(any());
    }

    // ---- LIB-12 / BR-02 RESERVED copy only for the READY holder ------------------------------

    private Reservation givenReadyReservation(Copy copy, Member holder) {
        Reservation r = new Reservation(item, holder, NOW.minus(Duration.ofDays(5)));
        ReflectionTestUtils.setField(r, "id", 500L);
        r.setStatus(ReservationStatus.READY);
        r.setAssignedCopy(copy);
        r.setHoldUntil(NOW.plus(Duration.ofDays(1)));
        lenient().when(reservations.findByAssignedCopyIdAndStatus(COPY_ID, ReservationStatus.READY))
                .thenReturn(Optional.of(r));
        return r;
    }

    @Test
    @DisplayName("BR-02: RESERVED copy -> loaned to the READY holder, reservation FULFILLED")
    void reservedCopyIsLoanedToReadyHolder() {
        Copy copy = givenCopy(CopyState.RESERVED);
        givenMember(member);
        Reservation reservation = givenReadyReservation(copy, member);
        AtomicReference<Loan> loan = new AtomicReference<>();

        assertThatCode(() -> loan.set(service.borrow(COPY_ID, MEMBER_ID))).doesNotThrowAnyException();

        assertThat(loan.get().getMember()).isSameAs(member);
        assertThat(copy.getState()).isEqualTo(CopyState.LOANED);
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.FULFILLED);
        assertThat(reservation.getAssignedCopy()).as("SR-02: assignedCopy kept as history").isSameAs(copy);
    }

    @Test
    @DisplayName("BR-02 + BR-03 (AS-17): READY holder at the limit -> rejected, copy RESERVED, reservation READY")
    void readyHolderAtLimitIsRejected() {
        Copy copy = givenCopy(CopyState.RESERVED);
        givenMember(member);
        Reservation reservation = givenReadyReservation(copy, member);
        when(loans.countByMemberIdAndStatus(MEMBER_ID, LoanStatus.ACTIVE)).thenReturn(3L);

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(BorrowingLimitExceededException.class)
                .hasMessage("Member already has 3 items on loan (limit 3).");
        assertThat(copy.getState()).isEqualTo(CopyState.RESERVED);
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.READY);
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("BR-02 grace window (SR-02 v1.1): holdUntil passed, expiry not yet run -> holder may collect")
    void holderMayCollectInGraceWindow() {
        Copy copy = givenCopy(CopyState.RESERVED);
        givenMember(member);
        Reservation reservation = givenReadyReservation(copy, member);
        reservation.setHoldUntil(NOW.minus(Duration.ofMinutes(1)));

        Loan loan = service.borrow(COPY_ID, MEMBER_ID);

        assertThat(loan.getMember()).isSameAs(member);
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.FULFILLED);
    }

    @Test
    @DisplayName("BR-02 grace window (SR-02 v1.1): holdUntil passed, expiry not yet run -> others still rejected")
    void othersAreRejectedInGraceWindow() {
        Copy copy = givenCopy(CopyState.RESERVED);
        givenMember(member);
        Reservation reservation = givenReadyReservation(copy, member(99L, true));
        reservation.setHoldUntil(NOW.minus(Duration.ofMinutes(1)));

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(CopyNotAvailableException.class)
                .hasMessage("This copy is held for another member.");
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(copy.getState()).isEqualTo(CopyState.RESERVED);
    }

    @Test
    @DisplayName("BR-02: RESERVED copy -> anyone else gets 'held for another member', nothing changes")
    void reservedCopyIsRejectedForAnotherMember() {
        Copy copy = givenCopy(CopyState.RESERVED);
        givenMember(member);
        Reservation reservation = givenReadyReservation(copy, member(99L, true));

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(CopyNotAvailableException.class)
                .hasMessage("This copy is held for another member.");

        assertThat(copy.getState()).isEqualTo(CopyState.RESERVED);
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.READY);
        verify(loans, never()).save(any());
    }

    // ---- LIB-13 / BR-08 concurrency (unit level; the real races are in LoanConcurrencyIT) ------

    @Test
    @DisplayName("BR-08: the member is loaded with a row lock (serialises limit checks per member)")
    void memberIsLoadedWithRowLock() {
        givenCopy(CopyState.AVAILABLE);
        givenMember(member);

        service.borrow(COPY_ID, MEMBER_ID);

        verify(members).findByIdForUpdate(MEMBER_ID);
        verify(members, never()).findById(any());
    }

    @Test
    @DisplayName("BR-08 b (SR-19): active loans are counted only after the member row lock is held")
    void limitIsCountedAfterMemberLock() {
        givenCopy(CopyState.AVAILABLE);
        givenMember(member);

        service.borrow(COPY_ID, MEMBER_ID);

        InOrder inOrder = inOrder(members, loans);
        inOrder.verify(members).findByIdForUpdate(MEMBER_ID);
        inOrder.verify(loans).countByMemberIdAndStatus(MEMBER_ID, LoanStatus.ACTIVE);
    }

    @Test
    @DisplayName("BR-08: an optimistic-lock conflict on the copy surfaces as ConcurrentLoanException")
    void optimisticLockConflictIsTranslated() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        givenMember(member);
        lenient().when(copies.saveAndFlush(copy))
                .thenThrow(new ObjectOptimisticLockingFailureException(Copy.class, COPY_ID));

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(ConcurrentLoanException.class)
                .hasMessage("Copy was just lent by another desk.");
    }

    @Test
    @DisplayName("BR-08 (PR-LIB-13 C-05): member lock wait timeout -> ConcurrentLoanException, not a raw DAO error")
    void memberLockTimeoutIsTranslated() {
        givenCopy(CopyState.AVAILABLE);
        when(members.findByIdForUpdate(MEMBER_ID)).thenThrow(new CannotAcquireLockException("lock timeout"));

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(ConcurrentLoanException.class)
                .hasMessage("Copy was just lent by another desk.")
                .hasCauseInstanceOf(CannotAcquireLockException.class);
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("BR-08 (PR-LIB-13 C-05): row lock failure while flushing the copy -> ConcurrentLoanException")
    void pessimisticFailureOnFlushIsTranslated() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        givenMember(member);
        lenient().when(copies.saveAndFlush(copy)).thenThrow(new PessimisticLockingFailureException("deadlock"));

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(ConcurrentLoanException.class)
                .hasMessage("Copy was just lent by another desk.");
    }

    // ---- LIB-13 / PR-LIB-24 C-01: Item lock first (ADR-002 order Item -> Member -> Copy) ------------

    @Test
    @DisplayName("ADR-002: borrow takes the Item lock, then the Member lock, then re-reads the copy")
    void itemLockThenMemberLockThenCopyReRead() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        givenMember(member);

        service.borrow(COPY_ID, MEMBER_ID);

        InOrder inOrder = inOrder(queueLock, members, em, loans);
        inOrder.verify(queueLock).lock(item.getId());
        inOrder.verify(members).findByIdForUpdate(MEMBER_ID);
        inOrder.verify(em).refresh(copy);
        inOrder.verify(loans).countByMemberIdAndStatus(MEMBER_ID, LoanStatus.ACTIVE);
    }

    @Test
    @DisplayName("ADR-002: the copy state after the locks decides - AVAILABLE before, LOANED after -> 'just lent'")
    void copyLentWhileWaitingForLocksIsConcurrentLoan() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        givenMember(member);
        doAnswer(inv -> { copy.setState(CopyState.LOANED); return null; }).when(em).refresh(copy);

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(ConcurrentLoanException.class)
                .hasMessage("Copy was just lent by another desk.");
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("ADR-002: hold expired/cancelled while waiting (copy re-allocated) -> 'held for another member'")
    void holdReallocatedWhileWaitingForLocksIsRejected() {
        Copy copy = givenCopy(CopyState.RESERVED);
        givenMember(member);
        Reservation mine = givenReadyReservation(copy, member);
        Reservation theirs = new Reservation(item, member(99L, true), NOW.minus(Duration.ofDays(1)));
        theirs.setStatus(ReservationStatus.READY);
        theirs.setAssignedCopy(copy);
        // before the locks the stale state is "mine"; the refresh shows what the expiry run committed
        AtomicBoolean reRead = new AtomicBoolean();
        lenient().when(reservations.findByAssignedCopyIdAndStatus(COPY_ID, ReservationStatus.READY))
                .thenAnswer(inv -> Optional.of(reRead.get() ? theirs : mine));
        doAnswer(inv -> {
            mine.setStatus(ReservationStatus.EXPIRED);
            reRead.set(true);
            return null;
        }).when(em).refresh(copy);

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(CopyNotAvailableException.class)
                .hasMessage("This copy is held for another member.");
        assertThat(mine.getStatus()).isEqualTo(ReservationStatus.EXPIRED);
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("BR-08 (PR-LIB-13 C-05): Item lock wait timeout -> ConcurrentLoanException, member not locked")
    void itemLockTimeoutIsTranslated() {
        givenCopy(CopyState.RESERVED);
        givenMember(member);
        when(queueLock.lock(item.getId())).thenThrow(new CannotAcquireLockException("lock timeout"));

        assertThatThrownBy(() -> service.borrow(COPY_ID, MEMBER_ID))
                .isInstanceOf(ConcurrentLoanException.class)
                .hasMessage("Copy was just lent by another desk.");
        verify(members, never()).findByIdForUpdate(any());
        verify(loans, never()).save(any());
    }

    // ---- LIB-32b circulation desk: barcode + username (RC-37, SRS §7.1) ------------------------

    @Test
    @DisplayName("LIB-32b desk: barcode + username lends the copy to that member (UR-02, RC-37)")
    void lendAtDeskResolvesMemberByUsername() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        lenient().when(copies.findByBarcode("C-7")).thenReturn(Optional.of(copy));
        lenient().when(members.findByUsername("user42")).thenReturn(Optional.of(member));
        givenMember(member);

        Loan loan = service.lendAtDesk("C-7", "user42");

        assertThat(loan.getCopy()).isSameAs(copy);
        assertThat(loan.getMember()).isSameAs(member);
        assertThat(copy.getState()).isEqualTo(CopyState.LOANED);
    }

    @Test
    @DisplayName("LIB-32b desk: input is trimmed (scanner adds spaces/newline)")
    void lendAtDeskTrimsInput() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        lenient().when(copies.findByBarcode("C-7")).thenReturn(Optional.of(copy));
        lenient().when(members.findByUsername("user42")).thenReturn(Optional.of(member));
        givenMember(member);

        Loan loan = service.lendAtDesk("  C-7\n", " user42 ");

        assertThat(loan.getCopy()).isSameAs(copy);
    }

    @Test
    @DisplayName("LIB-32b desk: unknown barcode is reported before the member (SRS §7.1 check order)")
    void lendAtDeskUnknownBarcodeFirst() {
        lenient().when(copies.findByBarcode("C-404")).thenReturn(Optional.empty());
        lenient().when(members.findByUsername("nobody")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.lendAtDesk("C-404", "nobody"))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("No copy with barcode C-404.");
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("LIB-32b desk: unknown username -> 'No member with username X.', nothing changes")
    void lendAtDeskUnknownUsername() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        lenient().when(copies.findByBarcode("C-7")).thenReturn(Optional.of(copy));
        lenient().when(members.findByUsername("nobody")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.lendAtDesk("C-7", "nobody"))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("No member with username nobody.");
        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
        verify(loans, never()).save(any());
    }

    @Test
    @DisplayName("LIB-32b desk: the BR-03 limit still applies (SR-03 message)")
    void lendAtDeskKeepsLimitRule() {
        Copy copy = givenCopy(CopyState.AVAILABLE);
        lenient().when(copies.findByBarcode("C-7")).thenReturn(Optional.of(copy));
        lenient().when(members.findByUsername("user42")).thenReturn(Optional.of(member));
        givenMember(member);
        when(loans.countByMemberIdAndStatus(MEMBER_ID, LoanStatus.ACTIVE)).thenReturn(3L);

        assertThatThrownBy(() -> service.lendAtDesk("C-7", "user42"))
                .isInstanceOf(BorrowingLimitExceededException.class)
                .hasMessage("Member already has 3 items on loan (limit 3).");
        assertThat(copy.getState()).isEqualTo(CopyState.AVAILABLE);
    }
}
