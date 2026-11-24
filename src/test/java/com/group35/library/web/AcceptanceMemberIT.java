package com.group35.library.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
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
 * LIB-32a acceptance tests for the member pages: real Spring context, MockMvc through the security
 * filter chain, H2. Each test creates its own rows (seed off) and deletes them afterwards.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false"})
class AcceptanceMemberIT {

    @Autowired MockMvc mvc;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;
    @Autowired MemberRepository members;
    @Autowired LoanRepository loans;
    @Autowired ReservationRepository reservations;

    private final List<Item> createdItems = new ArrayList<>();
    private final List<Member> createdMembers = new ArrayList<>();
    private final List<Copy> createdCopies = new ArrayList<>();
    private final List<Loan> createdLoans = new ArrayList<>();

    Member alice;
    Member bob;
    Member borrower;

    @BeforeEach
    void members() {
        alice = member("acc-alice", "Alice Acceptance");
        bob = member("acc-bob", "Bob Acceptance");
        borrower = member("acc-borrower", "Bora Borrower");
    }

    @AfterEach
    void deleteCreatedRows() {
        List<Long> itemIds = createdItems.stream().map(Item::getId).toList();
        reservations.deleteAll(reservations.findAll().stream()
                .filter(r -> itemIds.contains(r.getItem().getId())).toList());
        loans.deleteAll(createdLoans);
        copies.deleteAll(createdCopies);
        items.deleteAll(createdItems);
        members.deleteAll(createdMembers);
    }

    // ---------------------------------------------------------------- scenarios

    @Test
    @DisplayName("UR-01, SR-18, SR-15, NFR-06: member searches and sees availability and due date, never the borrower")
    void memberSearchesAndSeesAvailabilityWithoutBorrowerIdentity() throws Exception {
        // Given "Acc Data Structures" with 2 AVAILABLE copies and "Acc Data Mining" whose 2 copies are on loan
        Item structures = item("9780000000011", "Acc Data Structures", "Donald Knuth");
        copy("ACC-S1", structures, CopyState.AVAILABLE);
        copy("ACC-S2", structures, CopyState.AVAILABLE);
        Item mining = item("9780000000028", "Acc Data Mining", "Jiawei Han");
        Instant d1 = Instant.now().plus(Duration.ofDays(3)).truncatedTo(ChronoUnit.SECONDS);
        Instant d2 = Instant.now().plus(Duration.ofDays(10)).truncatedTo(ChronoUnit.SECONDS);
        loan(copy("ACC-M1", mining, CopyState.LOANED), borrower, d2);
        loan(copy("ACC-M2", mining, CopyState.LOANED), borrower, d1);

        // When the member searches "acc data"
        // Then both titles are listed with their counts, the unavailable one with the earliest due date D1
        mvc.perform(get("/catalog").param("q", "acc data").with(as(alice)))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(
                        containsString("Acc Data Structures"), containsString("2 of 2 available"),
                        containsString("Acc Data Mining"), containsString("0 of 2 available"),
                        containsString("Next due " + DisplayFormat.day(d1)),
                        not(containsString(DisplayFormat.day(d2))),
                        not(containsString("Bora Borrower")), not(containsString("acc-borrower")))));

        // And searching the author in another case, or the hyphenated ISBN, finds only "Data Structures"
        mvc.perform(get("/catalog").param("q", "KNUTH").with(as(alice)))
                .andExpect(content().string(allOf(containsString("Acc Data Structures"),
                        not(containsString("Acc Data Mining")))));
        mvc.perform(get("/catalog").param("q", "978-0-00-000001-1").with(as(alice)))
                .andExpect(content().string(allOf(containsString("Acc Data Structures"),
                        not(containsString("Acc Data Mining")))));

        // And the item page lists the copies with state and due date, still without the borrower
        mvc.perform(get("/catalog/" + mining.getId()).with(as(alice)))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(
                        containsString("ACC-M1"), containsString("ACC-M2"), containsString("LOANED"),
                        containsString(DisplayFormat.day(d1)), containsString(DisplayFormat.day(d2)),
                        not(containsString("Bora Borrower")), not(containsString("acc-borrower")))));

        // And a search without a match says so
        mvc.perform(get("/catalog").param("q", "zzz-no-such-title").with(as(alice)))
                .andExpect(content().string(containsString("No titles match")));
    }

    @Test
    @DisplayName("UR-04, SR-08, RC-36: reserve a title with no copy on the shelf; queue positions 1 and 2")
    void memberReservesUnavailableTitleAndSeesQueuePosition() throws Exception {
        // Given a title whose only copy is on loan
        Item item = item("9780000000035", "Acc Linear Algebra", "Gilbert Strang");
        loan(copy("ACC-L1", item, CopyState.LOANED), borrower, Instant.now().plus(Duration.ofDays(5)));

        // Then the catalogue offers a Reserve button for it
        mvc.perform(get("/catalog").param("q", "Acc Linear").with(as(alice)))
                .andExpect(content().string(containsString("Reserve")));

        // When Alice reserves it
        mvc.perform(post("/me/reservations").param("itemId", item.getId().toString()).with(csrf()).with(as(alice)))
                .andExpect(redirectedUrl("/me"))
                .andExpect(flash().attribute("success", containsString("number 1 in the queue")));

        // Then My library shows the WAITING reservation with queue position 1
        mvc.perform(get("/me").with(as(alice)))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(containsString("Acc Linear Algebra"),
                        containsString("Waiting"), containsString("Number 1 in the queue"))));

        // When Bob reserves the same title, Then he is number 2, and Alice is still number 1
        mvc.perform(post("/me/reservations").param("itemId", item.getId().toString()).with(csrf()).with(as(bob)))
                .andExpect(redirectedUrl("/me"))
                .andExpect(flash().attribute("success", containsString("number 2 in the queue")));
        mvc.perform(get("/me").with(as(bob)))
                .andExpect(content().string(allOf(containsString("Number 2 in the queue"),
                        not(containsString("Alice")))));
        mvc.perform(get("/me").with(as(alice)))
                .andExpect(content().string(containsString("Number 1 in the queue")));

        assertThat(reservations.findByItemIdAndStatusOrderByCreatedAtAscIdAsc(item.getId(), ReservationStatus.WAITING))
                .extracting(r -> r.getMember().getUsername()).containsExactly("acc-alice", "acc-bob");
    }

    @Test
    @DisplayName("SR-08 (a), NFR-08: reserving a title that has a copy on the shelf is refused with a plain message, nothing created")
    void reservingTitleWithAvailableCopyIsPolitelyRefused() throws Exception {
        // Given a title with an AVAILABLE copy
        Item item = item("9780000000042", "Acc Statistics", "David Freedman");
        copy("ACC-T1", item, CopyState.AVAILABLE);

        // Then no Reserve button is shown for it
        mvc.perform(get("/catalog/" + item.getId()).with(as(alice)))
                .andExpect(content().string(not(containsString(">Reserve<"))));

        // When Alice posts a reservation anyway
        // Then she is sent back to the title with a short plain message, no internal code, and nothing is created
        mvc.perform(post("/me/reservations").param("itemId", item.getId().toString()).with(csrf()).with(as(alice)))
                .andExpect(redirectedUrl("/catalog/" + item.getId()))
                .andExpect(flash().attribute("error", allOf(containsString("cannot be reserved"), containsString("available"),
                        not(containsString("RESERVATION_NOT_ALLOWED")), not(containsString("Exception")))));
        assertThat(reservations.findByMemberIdOrderByCreatedAtDesc(alice.getId())).isEmpty();
    }

    @Test
    @DisplayName("UR-05, SR-13, SR-15: a member cancels her own reservation but not someone else's")
    void memberCannotCancelSomeoneElsesReservation() throws Exception {
        // Given Bob's WAITING reservation and Alice's WAITING reservation for a title on loan
        Item item = item("9780000000059", "Acc Compilers", "Alfred Aho");
        loan(copy("ACC-C1", item, CopyState.LOANED), borrower, Instant.now().plus(Duration.ofDays(5)));
        Reservation bobs = reservations.save(new Reservation(item, bob, Instant.now().minusSeconds(60)));
        Reservation alices = reservations.save(new Reservation(item, alice, Instant.now()));

        // When Alice tries to cancel Bob's reservation
        // Then access is refused with a friendly page (no stack trace) and Bob's reservation is unchanged
        mvc.perform(post("/me/reservations/" + bobs.getId() + "/cancel").with(csrf()).with(as(alice)))
                .andExpect(status().isForbidden())
                .andExpect(content().string(allOf(containsString("You can only change your own reservations"),
                        not(containsString("Exception")), not(containsString("at com.group35")))));
        assertThat(reservations.findById(bobs.getId()).orElseThrow().getStatus()).isEqualTo(ReservationStatus.WAITING);

        // And Alice does not see Bob's reservation on her page
        mvc.perform(get("/me").with(as(alice)))
                .andExpect(content().string(allOf(containsString("Number 2 in the queue"), not(containsString("Bob")))));

        // When Alice cancels her own reservation, Then it is CANCELLED and she is told so
        mvc.perform(post("/me/reservations/" + alices.getId() + "/cancel").with(csrf()).with(as(alice)))
                .andExpect(redirectedUrl("/me"))
                .andExpect(flash().attribute("success", containsString("cancelled")));
        assertThat(reservations.findById(alices.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.CANCELLED);
        // And My library shows the SR-13 reason for the cancelled reservation
        mvc.perform(get("/me").with(as(alice)))
                .andExpect(content().string(containsString("cancelled by member")));

        // And cancelling it a second time is refused
        mvc.perform(post("/me/reservations/" + alices.getId() + "/cancel").with(csrf()).with(as(alice)))
                .andExpect(redirectedUrl("/me"))
                .andExpect(flash().attribute("error", containsString("Request rejected")));
    }

    @Test
    @DisplayName("Review focus - UR-09, SR-14: a member cannot open or post to /librarian/**")
    void memberCannotAccessLibrarianEndpoints() throws Exception {
        mvc.perform(get("/librarian").with(as(alice))).andExpect(status().isForbidden());
        mvc.perform(get("/librarian/holds").with(as(alice))).andExpect(status().isForbidden());
        mvc.perform(post("/librarian/loans").param("barcode", "ACC-X").param("username", "acc-alice")
                .with(csrf()).with(as(alice))).andExpect(status().isForbidden());
        mvc.perform(post("/librarian/returns").param("barcode", "ACC-X")
                .with(csrf()).with(as(alice))).andExpect(status().isForbidden());
        assertThat(loans.findByMemberIdOrderByLoanedAtDesc(alice.getId())).isEmpty();
    }

    @Test
    @DisplayName("SR-14 / BR-12: My library needs a signed-in MEMBER; unknown pages get a friendly 404")
    void myLibraryNeedsSignedInMemberAndUnknownItemIsFriendly404() throws Exception {
        mvc.perform(get("/me")).andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(post("/me/reservations").param("itemId", "1").with(csrf()))
                .andExpect(status().is3xxRedirection());
        mvc.perform(get("/catalog/999999").with(as(alice)))
                .andExpect(status().isNotFound())
                .andExpect(content().string(allOf(containsString("does not exist"), not(containsString("NOT_FOUND")))));
    }

    // ---------------------------------------------------------------- helpers

    private static RequestPostProcessor as(Member m) {
        return user(m.getUsername()).roles(m.getRole().name());
    }

    private Member member(String username, String fullName) {
        Member m = members.save(new Member(username, "{noop}x", fullName, MemberCategory.STUDENT, Role.MEMBER));
        createdMembers.add(m);
        return m;
    }

    private Item item(String isbn, String title, String author) {
        Item item = items.save(new Item(isbn, title, author, "Acceptance", 2024));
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

    private void loan(Copy copy, Member member, Instant dueAt) {
        createdLoans.add(loans.save(new Loan(copy, member, dueAt.minus(Duration.ofDays(14)), dueAt)));
    }
}
