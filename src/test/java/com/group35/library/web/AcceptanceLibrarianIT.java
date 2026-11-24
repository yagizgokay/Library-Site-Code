package com.group35.library.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import com.group35.library.domain.WithdrawalReason;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * LIB-32b acceptance tests for the librarian circulation desk: the main workflow end to end through the
 * real Spring context, the security filter chain (MockMvc) and H2. Each scenario is Given / When / Then and
 * names its SRS IDs. Seed data is off; the test creates its own rows ("desk-student1" plays the seeded
 * student1) and deletes them afterwards.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false"})
class AcceptanceLibrarianIT {

    @Autowired MockMvc mvc;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;
    @Autowired LoanRepository loans;
    @Autowired ReservationRepository reservations;

    private final List<Item> createdItems = new ArrayList<>();
    private final List<Member> createdMembers = new ArrayList<>();
    private final List<Copy> createdCopies = new ArrayList<>();

    Member librarian;
    Member student1;
    Member student2;

    @BeforeEach
    void members() {
        librarian = member("desk-librarian", "Lena Desk", Role.LIBRARIAN);
        student1 = member("desk-student1", "Sam Desk", Role.MEMBER);
        student2 = member("desk-student2", "Sara Desk", Role.MEMBER);
    }

    @AfterEach
    void deleteCreatedRows() {
        List<Long> itemIds = createdItems.stream().map(Item::getId).toList();
        List<Long> copyIds = createdCopies.stream().map(Copy::getId).toList();
        reservations.deleteAll(reservations.findAll().stream()
                .filter(r -> itemIds.contains(r.getItem().getId())).toList());
        loans.deleteAll(loans.findAll().stream().filter(l -> copyIds.contains(l.getCopy().getId())).toList());
        // by id: the desk changed these rows, so the in-test copies hold stale versions
        copies.deleteAllById(copyIds);
        items.deleteAllById(itemIds);
        members.deleteAllById(createdMembers.stream().map(Member::getId).toList());
    }

    // ---------------------------------------------------------------- (1) lend

    @Test
    @DisplayName("(1) UR-02, SR-01, SR-05, SR-17, RC-37: librarian lends an AVAILABLE copy to student1 by username")
    void librarianLendsAvailableCopyAndMemberSeesIt() throws Exception {
        // Given an AVAILABLE copy of "Desk Statistics"
        Item stats = item("9780000000301", "Desk Statistics");
        Copy copy = copy("DESK-0001", stats, CopyState.AVAILABLE);

        // When the librarian enters the barcode and the username (step 1 + 2)
        // Then the confirmation shows the member's full name and the title, and no loan exists yet (SR-17)
        mvc.perform(get("/librarian").param("barcode", "DESK-0001").param("username", "desk-student1")
                        .with(as(librarian)))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(containsString("Sam Desk"), containsString("Desk Statistics"),
                        containsString("Confirm loan"))));
        assertThat(loans.findByCopyIdAndStatus(copy.getId(), LoanStatus.ACTIVE)).isEmpty();

        // When the librarian confirms (step 3)
        Instant before = Instant.now();
        mvc.perform(post("/librarian/loans").param("barcode", "DESK-0001").param("username", "desk-student1")
                        .with(csrf()).with(as(librarian)))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/librarian"))
                .andExpect(flash().attribute("success", allOf(containsString("Lent “Desk Statistics”"),
                        containsString("to Sam Desk"), containsString("Due back on"))));

        // Then the copy is LOANED with dueAt = loanedAt + 14 days (SR-05)
        assertThat(copies.findById(copy.getId()).orElseThrow().getState()).isEqualTo(CopyState.LOANED);
        Loan loan = loans.findByCopyIdAndStatus(copy.getId(), LoanStatus.ACTIVE).orElseThrow();
        assertThat(loan.getMember().getId()).isEqualTo(student1.getId());
        assertThat(loan.getLoanedAt()).isAfterOrEqualTo(before.minusSeconds(1));
        assertThat(Duration.between(loan.getLoanedAt(), loan.getDueAt())).isEqualTo(Duration.ofDays(14));

        // And student1 sees the loan with its due date in My library (UR-06)
        mvc.perform(get("/me").with(as(student1)))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(containsString("Desk Statistics"), containsString("DESK-0001"),
                        containsString(DisplayFormat.day(loan.getDueAt())))));

        // And the librarian's active-loan list shows it with the member name
        mvc.perform(get("/librarian/loans").with(as(librarian)))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(containsString("DESK-0001"), containsString("Sam Desk"))));
    }

    @Test
    @DisplayName("SR-17: unknown barcode or username at the desk -> SRS sentence, no confirm button, no loan")
    void unknownBarcodeOrUsernameOffersNoConfirm() throws Exception {
        copy("DESK-0002", item("9780000000302", "Desk Algebra"), CopyState.AVAILABLE);

        mvc.perform(get("/librarian").param("barcode", "DESK-404").param("username", "desk-student1")
                        .with(as(librarian)))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(containsString("No copy with barcode DESK-404."),
                        not(containsString("Confirm loan")))));
        mvc.perform(get("/librarian").param("barcode", "DESK-0002").param("username", "nobody")
                        .with(as(librarian)))
                .andExpect(content().string(allOf(containsString("No member with username nobody."),
                        not(containsString("Confirm loan")))));
        assertThat(loans.findByMemberIdOrderByLoanedAtDesc(student1.getId())).isEmpty();
    }

    // ---------------------------------------------------------------- (2) limit

    @Test
    @DisplayName("(2) SR-03 / BR-03 (CR-01): a 4th loan to a STUDENT is rejected with the SRS message; nothing changes")
    void borrowBeyondStudentLimitIsRejected() throws Exception {
        // Given student1 (STUDENT, limit 3) already has 3 active loans and another copy is AVAILABLE
        Item item = item("9780000000303", "Desk Limits");
        for (int i = 1; i <= 3; i++) {
            Copy c = copy("DESK-L" + i, item, CopyState.LOANED);
            loans.save(new Loan(c, student1, Instant.now(), Instant.now().plus(Duration.ofDays(14))));
        }
        Copy fourth = copy("DESK-L4", item("9780000000304", "Desk Fourth"), CopyState.AVAILABLE);

        // When the librarian lends it to student1
        // Then the desk says why, in the SRS words, and nothing changes
        mvc.perform(post("/librarian/loans").param("barcode", "DESK-L4").param("username", "desk-student1")
                        .with(csrf()).with(as(librarian)))
                .andExpect(redirectedUrl("/librarian"))
                .andExpect(flash().attribute("error", containsString("Member already has 3 items on loan (limit 3).")));
        assertThat(copies.findById(fourth.getId()).orElseThrow().getState()).isEqualTo(CopyState.AVAILABLE);
        assertThat(loans.countByMemberIdAndStatus(student1.getId(), LoanStatus.ACTIVE)).isEqualTo(3);
    }

    // ---------------------------------------------------------------- (3) return -> hold -> pickup

    @Test
    @DisplayName("(3) UR-03, SR-06, SR-16, SR-02, CR-02: return with a waiting member -> hold 2 days -> pickup FULFILLED")
    void returnWithWaitingReservationThenPickup() throws Exception {
        // Given student1 has the only copy of "Desk Queue" on loan and student2 is WAITING for the title
        Item queueItem = item("9780000000305", "Desk Queue");
        Copy copy = copy("DESK-Q1", queueItem, CopyState.LOANED);
        loans.save(new Loan(copy, student1, Instant.now().minus(Duration.ofDays(3)),
                Instant.now().plus(Duration.ofDays(11))));
        Reservation waiting = reservations.save(new Reservation(queueItem, student2, Instant.now().minusSeconds(60)));

        // When the librarian returns the copy
        Instant before = Instant.now();
        mvc.perform(post("/librarian/returns").param("barcode", "DESK-Q1").with(csrf()).with(as(librarian)))
                .andExpect(redirectedUrl("/librarian?focus=return"))
                .andExpect(flash().attribute("success", allOf(containsString("Returned “Desk Queue”"),
                        containsString("from Sam Desk"), containsString("hold shelf for Sara Desk"))));
        Instant after = Instant.now();

        // Then the copy is set aside (RESERVED) and student2's reservation is READY until now + 2 days
        assertThat(copies.findById(copy.getId()).orElseThrow().getState()).isEqualTo(CopyState.RESERVED);
        Reservation ready = reservations.findById(waiting.getId()).orElseThrow();
        assertThat(ready.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(ready.getHoldUntil()).isBetween(before.plus(Duration.ofDays(2)).minusSeconds(1),
                after.plus(Duration.ofDays(2)));

        // And student2 sees "Ready for pickup" with the hold end in My library (UR-06)
        mvc.perform(get("/me").with(as(student2)))
                .andExpect(content().string(allOf(containsString("Ready for pickup"),
                        containsString("Please collect it by " + DisplayFormat.dayTime(ready.getHoldUntil())))));

        // And the hold shelf lists barcode, title, member and holdUntil (SR-16)
        mvc.perform(get("/librarian/holds").with(as(librarian)))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(containsString("DESK-Q1"), containsString("Desk Queue"),
                        containsString("Sara Desk"), containsString(DisplayFormat.dayTime(ready.getHoldUntil())))));

        // When the librarian lends the held copy to student1 (not the holder), Then it is refused (SR-02)
        mvc.perform(post("/librarian/loans").param("barcode", "DESK-Q1").param("username", "desk-student1")
                        .with(csrf()).with(as(librarian)))
                .andExpect(flash().attribute("error", containsString("This copy is held for another member.")));

        // When the librarian lends it to student2 (pickup), Then the loan exists and the hold is FULFILLED
        mvc.perform(post("/librarian/loans").param("barcode", "DESK-Q1").param("username", "desk-student2")
                        .with(csrf()).with(as(librarian)))
                .andExpect(flash().attribute("success", containsString("to Sara Desk")));
        assertThat(reservations.findById(waiting.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.FULFILLED);
        assertThat(copies.findById(copy.getId()).orElseThrow().getState()).isEqualTo(CopyState.LOANED);
        assertThat(loans.findByCopyIdAndStatus(copy.getId(), LoanStatus.ACTIVE).orElseThrow().getMember().getId())
                .isEqualTo(student2.getId());
    }

    @Test
    @DisplayName("UR-03, SR-06: return with nobody waiting -> back on the shelf (AVAILABLE)")
    void returnWithoutQueueGoesBackOnTheShelf() throws Exception {
        Copy copy = copy("DESK-R1", item("9780000000306", "Desk Shelf"), CopyState.LOANED);
        loans.save(new Loan(copy, student1, Instant.now(), Instant.now().plus(Duration.ofDays(14))));

        mvc.perform(post("/librarian/returns").param("barcode", "DESK-R1").with(csrf()).with(as(librarian)))
                .andExpect(flash().attribute("success", containsString("Place it back on the shelf.")));
        assertThat(copies.findById(copy.getId()).orElseThrow().getState()).isEqualTo(CopyState.AVAILABLE);
    }

    // ---------------------------------------------------------------- (4) return not on loan

    @Test
    @DisplayName("(4) SR-07 / BR-11: returning a copy that is not on loan -> SRS sentence, nothing changes")
    void returnOfCopyNotOnLoanIsRejected() throws Exception {
        Copy copy = copy("DESK-N1", item("9780000000307", "Desk Not Lent"), CopyState.AVAILABLE);

        mvc.perform(post("/librarian/returns").param("barcode", "DESK-N1").with(csrf()).with(as(librarian)))
                .andExpect(redirectedUrl("/librarian?focus=return"))
                .andExpect(flash().attribute("error",
                        containsString("This copy is not on loan and cannot be returned.")));
        assertThat(copies.findById(copy.getId()).orElseThrow().getState()).isEqualTo(CopyState.AVAILABLE);
        assertThat(loans.findAll().stream().filter(l -> l.getCopy().getId().equals(copy.getId()))).isEmpty();
    }

    // ---------------------------------------------------------------- (5) withdraw

    @Test
    @DisplayName("(5) UR-07, SR-11 / BR-09: withdraw without a reason is rejected; with a reason the copy is WITHDRAWN")
    void withdrawNeedsAReason() throws Exception {
        Copy copy = copy("DESK-W1", item("9780000000308", "Desk Withdraw"), CopyState.AVAILABLE);

        // When the librarian withdraws without choosing a reason, Then it is rejected and nothing changes
        mvc.perform(post("/librarian/withdrawals").param("barcode", "DESK-W1").param("reason", "")
                        .with(csrf()).with(as(librarian)))
                .andExpect(redirectedUrl("/librarian?focus=withdraw"))
                .andExpect(flash().attribute("error", containsString("A withdrawal reason is required")));
        assertThat(copies.findById(copy.getId()).orElseThrow().getState()).isEqualTo(CopyState.AVAILABLE);

        // When the librarian withdraws with reason DAMAGED, Then it is WITHDRAWN and the reason is stored
        mvc.perform(post("/librarian/withdrawals").param("barcode", "DESK-W1").param("reason", "DAMAGED")
                        .with(csrf()).with(as(librarian)))
                .andExpect(flash().attribute("success", containsString("Reason: Damaged.")));
        Copy withdrawn = copies.findById(copy.getId()).orElseThrow();
        assertThat(withdrawn.getState()).isEqualTo(CopyState.WITHDRAWN);
        assertThat(withdrawn.getWithdrawalReason()).isEqualTo(WithdrawalReason.DAMAGED);
    }

    // ---------------------------------------------------------------- librarian cancel

    @Test
    @DisplayName("SR-13 / BR-10: a librarian cancels a member's reservation -> 'cancelled by the library' in My library")
    void librarianCancelsAnyReservation() throws Exception {
        Item item = item("9780000000309", "Desk Cancel");
        Copy copy = copy("DESK-C1", item, CopyState.LOANED);
        loans.save(new Loan(copy, student1, Instant.now(), Instant.now().plus(Duration.ofDays(14))));
        Reservation r = reservations.save(new Reservation(item, student2, Instant.now()));

        mvc.perform(get("/librarian/holds").with(as(librarian)))
                .andExpect(content().string(allOf(containsString("Waiting reservations"), containsString("Sara Desk"))));
        mvc.perform(post("/librarian/reservations/" + r.getId() + "/cancel").with(csrf()).with(as(librarian)))
                .andExpect(redirectedUrl("/librarian/holds"))
                .andExpect(flash().attribute("success", containsString("Cancelled the reservation of Sara Desk")));

        Reservation cancelled = reservations.findById(r.getId()).orElseThrow();
        assertThat(cancelled.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
        assertThat(cancelled.getCancelReason()).isEqualTo("cancelled by the library");
        mvc.perform(get("/me").with(as(student2))).andExpect(content().string(containsString("cancelled by the library")));
    }

    // ---------------------------------------------------------------- (6) access + keyboard

    /**
     * (6) SR-14 / BR-12: a MEMBER is refused. GET /librarian, GET /librarian/holds, POST /librarian/loans and
     * POST /librarian/returns are already covered by {@code AcceptanceMemberIT.memberCannotAccessLibrarianEndpoints}
     * (LIB-32a); this test covers the remaining desk endpoints.
     */
    @Test
    @DisplayName("(6) SR-14 / BR-12: a MEMBER gets 403 on the other desk endpoints, nothing changes")
    void memberCannotUseRemainingDeskEndpoints() throws Exception {
        Copy copy = copy("DESK-S1", item("9780000000310", "Desk Security"), CopyState.AVAILABLE);
        Reservation r = reservations.save(new Reservation(copy.getItem(), student2, Instant.now()));

        mvc.perform(get("/librarian/loans").with(as(student1))).andExpect(status().isForbidden());
        mvc.perform(post("/librarian/withdrawals").param("barcode", "DESK-S1").param("reason", "LOST")
                .with(csrf()).with(as(student1))).andExpect(status().isForbidden());
        mvc.perform(post("/librarian/reservations/" + r.getId() + "/cancel")
                .with(csrf()).with(as(student1))).andExpect(status().isForbidden());

        assertThat(copies.findById(copy.getId()).orElseThrow().getState()).isEqualTo(CopyState.AVAILABLE);
        assertThat(reservations.findById(r.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.WAITING);
    }

    @Test
    @DisplayName("NFR-04: the barcode field is focused on load; after a return the return field is focused")
    void barcodeFieldIsFocusedOnLoad() throws Exception {
        mvc.perform(get("/librarian").with(as(librarian)))
                .andExpect(content().string(allOf(focused("lend-barcode"), not(focused("return-barcode")))));
        mvc.perform(get("/librarian").param("focus", "return").with(as(librarian)))
                .andExpect(content().string(allOf(focused("return-barcode"), not(focused("lend-barcode")))));
        // With the SR-17 confirmation shown, Enter on the focused Confirm button completes the loan
        copy("DESK-K1", item("9780000000311", "Desk Keyboard"), CopyState.AVAILABLE);
        mvc.perform(get("/librarian").param("barcode", "DESK-K1").param("username", "desk-student1")
                        .with(as(librarian)))
                .andExpect(content().string(focused("lend-confirm-button")));
    }

    /** The element with this id carries the autofocus attribute. */
    private static org.hamcrest.Matcher<String> focused(String id) {
        return matchesPattern(Pattern.compile("(?s).*<[^>]*id=\"" + id + "\"[^>]*autofocus[^>]*>.*"));
    }

    // ---------------------------------------------------------------- helpers

    private static RequestPostProcessor as(Member m) {
        return user(m.getUsername()).roles(m.getRole().name());
    }

    private Member member(String username, String fullName, Role role) {
        Member m = members.save(new Member(username, "{noop}x", fullName, MemberCategory.STUDENT, role));
        createdMembers.add(m);
        return m;
    }

    private Item item(String isbn, String title) {
        Item item = items.save(new Item(isbn, title, "Desk Author", "Acceptance", 2024));
        createdItems.add(item);
        return item;
    }

    private Copy copy(String barcode, Item item, CopyState state) {
        Copy c = new Copy(barcode, item);
        c.setState(state);
        c = copies.save(c);
        createdCopies.add(c);
        return c;
    }
}
