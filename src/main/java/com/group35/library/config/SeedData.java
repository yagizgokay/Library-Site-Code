package com.group35.library.config;

import com.group35.library.domain.*;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.LoanRepository;
import com.group35.library.repo.MemberRepository;
import com.group35.library.repo.ReservationRepository;
import com.group35.library.service.LibraryProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Synthetic demo data (no real persons). Runs only when the database is empty and
 * {@code library.seed=true}. Reset procedure: see docs/setup-guide.md.
 *
 * <p>The first five titles and their copies C-0001..C-0009 are unchanged from the original seed, and
 * those copies stay AVAILABLE, so the setup guide's walkthrough (lend C-0001 to student1) still works.
 * The extra titles carry a small, consistent circulation history: active and overdue loans, a queue,
 * a READY hold, a withdrawn copy and some closed loans/reservations, so every screen has something to show.
 * Every row respects the state rules: an ACTIVE loan's copy is LOANED, a READY hold's copy is RESERVED,
 * WAITING reservations exist only for titles with no AVAILABLE copy, and no member exceeds a limit.
 */
@Component
@ConditionalOnProperty(name = "library.seed", havingValue = "true", matchIfMissing = true)
public class SeedData implements CommandLineRunner {
    private static final Logger log = LoggerFactory.getLogger(SeedData.class);

    private final MemberRepository members;
    private final ItemRepository items;
    private final CopyRepository copies;
    private final LoanRepository loans;
    private final ReservationRepository reservations;
    private final PasswordEncoder encoder;
    private final Clock clock;
    private final LibraryProperties props;

    /** First copies of each title by title, in barcode order. */
    private final Map<String, List<Copy>> copiesByTitle = new HashMap<>();
    private final Map<String, Item> itemsByTitle = new HashMap<>();

    public SeedData(MemberRepository members, ItemRepository items, CopyRepository copies, LoanRepository loans,
                    ReservationRepository reservations, PasswordEncoder encoder, Clock clock, LibraryProperties props) {
        this.members = members;
        this.items = items;
        this.copies = copies;
        this.loans = loans;
        this.reservations = reservations;
        this.encoder = encoder;
        this.clock = clock;
        this.props = props;
    }

    @Override
    @Transactional
    public void run(String... args) {
        if (members.count() > 0) {
            return;
        }
        String pw = encoder.encode("demo123");
        member("librarian", pw, "Lena Librarian", MemberCategory.ACADEMIC, Role.LIBRARIAN);
        Member student1 = member("student1", pw, "Sam Student", MemberCategory.STUDENT, Role.MEMBER);
        Member student2 = member("student2", pw, "Sara Student", MemberCategory.STUDENT, Role.MEMBER);
        Member academic1 = member("academic1", pw, "Dr. Alex Academic", MemberCategory.ACADEMIC, Role.MEMBER);
        member("librarian2", pw, "Leo Librarian", MemberCategory.ACADEMIC, Role.LIBRARIAN);
        Member student3 = member("student3", pw, "Sky Student", MemberCategory.STUDENT, Role.MEMBER);
        Member student4 = member("student4", pw, "Sunny Student", MemberCategory.STUDENT, Role.MEMBER);
        Member student5 = member("student5", pw, "Sasha Student", MemberCategory.STUDENT, Role.MEMBER);
        Member student6 = member("student6", pw, "Shay Student", MemberCategory.STUDENT, Role.MEMBER);
        Member academic2 = member("academic2", pw, "Prof. Ari Academic", MemberCategory.ACADEMIC, Role.MEMBER);
        Member inactive = member("inactive1", pw, "Ina Inactive", MemberCategory.STUDENT, Role.MEMBER);
        inactive.setActive(false);
        members.save(inactive);

        int n = 1;
        // Original seed, unchanged (C-0001..C-0009)
        n = title(n, 2, "9780132350884", "Clean Code", "Robert C. Martin", "Software Engineering", 2008);
        n = title(n, 2, "9780137081073", "Software Engineering", "Ian Sommerville", "Software Engineering", 2015);
        n = title(n, 1, "9780321125217", "Domain-Driven Design", "Eric Evans", "Software Engineering", 2003);
        n = title(n, 2, "9780262033848", "Introduction to Algorithms", "Thomas H. Cormen", "Computer Science", 2009);
        n = title(n, 2, "9780134685991", "Effective Java", "Joshua Bloch", "Programming", 2018);
        // Extended catalogue
        n = title(n, 3, "9780135957059", "The Pragmatic Programmer", "David Thomas, Andrew Hunt", "Software Engineering", 2019);
        n = title(n, 2, "9780201633610", "Design Patterns", "Erich Gamma et al.", "Software Engineering", 1994);
        n = title(n, 2, "9780134757599", "Refactoring", "Martin Fowler", "Software Engineering", 2018);
        n = title(n, 2, "9780735619678", "Code Complete", "Steve McConnell", "Software Engineering", 2004);
        n = title(n, 1, "9780201835953", "The Mythical Man-Month", "Frederick P. Brooks Jr.", "Software Engineering", 1995);
        n = title(n, 2, "9780137314942", "Clean Architecture", "Robert C. Martin", "Software Engineering", 2017);
        n = title(n, 2, "9780262510875", "Structure and Interpretation of Computer Programs", "Harold Abelson, Gerald Jay Sussman", "Computer Science", 1996);
        n = title(n, 2, "9781449373320", "Designing Data-Intensive Applications", "Martin Kleppmann", "Computer Science", 2017);
        n = title(n, 3, "9780133594140", "Computer Networking: A Top-Down Approach", "James F. Kurose, Keith W. Ross", "Computer Science", 2016);
        n = title(n, 2, "9781118063330", "Operating System Concepts", "Abraham Silberschatz", "Computer Science", 2012);
        n = title(n, 2, "9780073523323", "Database System Concepts", "Abraham Silberschatz", "Computer Science", 2010);
        n = title(n, 2, "9780131103627", "The C Programming Language", "Brian W. Kernighan, Dennis M. Ritchie", "Programming", 1988);
        n = title(n, 2, "9781593279509", "Eloquent JavaScript", "Marijn Haverbeke", "Programming", 2018);
        n = title(n, 2, "9781492056355", "Fluent Python", "Luciano Ramalho", "Programming", 2022);
        n = title(n, 2, "9780980232776", "Introduction to Linear Algebra", "Gilbert Strang", "Mathematics", 2016);
        n = title(n, 2, "9781285741550", "Calculus: Early Transcendentals", "James Stewart", "Mathematics", 2015);
        n = title(n, 2, "9780321794659", "Discrete Mathematics", "Kenneth H. Rosen", "Mathematics", 2012);
        n = title(n, 2, "9780345539434", "Cosmos", "Carl Sagan", "Science", 1980);
        n = title(n, 3, "9780553380163", "A Brief History of Time", "Stephen Hawking", "Science", 1988);
        n = title(n, 2, "9780198788607", "The Selfish Gene", "Richard Dawkins", "Science", 1976);
        n = title(n, 1, "9780062316097", "Sapiens", "Yuval Noah Harari", "History", 2014);
        n = title(n, 2, "9780393354324", "Guns, Germs, and Steel", "Jared Diamond", "History", 1997);
        n = title(n, 2, "9780374533557", "Thinking, Fast and Slow", "Daniel Kahneman", "Psychology", 2011);
        n = title(n, 2, "9780451524935", "1984", "George Orwell", "Fiction", 1949);
        n = title(n, 1, "9780451526342", "Animal Farm", "George Orwell", "Political", 1945);
        n = title(n, 3, "9780618640157", "The Lord of the Rings: The Fellowship of the Ring", "J.R.R. Tolkien", "Fiction", 1954);
        n = title(n, 2, "9780618002238", "The Lord of the Rings: The Two Towers", "J.R.R. Tolkien", "Fiction", 1954);
        n = title(n, 2, "9780618002245", "The Lord of the Rings: The Return of the King", "J.R.R. Tolkien", "Fiction", 1955);
        n = title(n, 2, "9780156012195", "The Little Prince", "Antoine de Saint-Exupéry", "Fiction", 1943);
        n = title(n, 2, "9780141439471", "Frankenstein", "Mary Shelley", "Fiction", 1818);
        n = title(n, 2, "9780141439518", "Pride and Prejudice", "Jane Austen", "Fiction", 1813);
        n = title(n, 2, "9780486415871", "Crime and Punishment", "Fyodor Dostoevsky", "Fiction", 1866);
        n = title(n, 2, "9780140449266", "Journey to the Center of the Earth", "Jules Verne", "Adventure", 1864);
        n = title(n, 2, "9780141439846", "The Invisible Man", "H.G. Wells", "Fiction", 1897);
        n = title(n, 2, "9780679783268", "Forrest Gump", "Winston Groom", "Drama", 1986);
        n = title(n, 2, "9780140449136", "Meditations", "Marcus Aurelius", "Philosophy", 180);
        title(n, 2, "9780141441146", "The Wealth of Nations", "Adam Smith", "Economics", 1776);

        // Active loans (due = loanedAt + loan-days); some are overdue on purpose
        loan(student1, "The Pragmatic Programmer", 0, 20);      // overdue
        loan(student1, "Design Patterns", 0, 3);
        loan(student2, "Refactoring", 0, 10);
        loan(student2, "1984", 0, 17);                          // overdue
        loan(academic1, "Structure and Interpretation of Computer Programs", 0, 5);
        loan(academic1, "The Mythical Man-Month", 0, 1);
        loan(academic1, "Cosmos", 0, 12);
        loan(student3, "Animal Farm", 0, 7);
        loan(student4, "Code Complete", 0, 9);
        loan(academic2, "Code Complete", 1, 15);                // overdue
        loan(academic2, "The Lord of the Rings: The Fellowship of the Ring", 0, 2);
        loan(student5, "Designing Data-Intensive Applications", 0, 13);
        loan(student6, "Fluent Python", 0, 4);

        // Queues for titles with no copy on the shelf
        waiting(student4, "Animal Farm", 5);
        waiting(student1, "Animal Farm", 2);
        waiting(student6, "Code Complete", 3);
        waiting(student5, "The Mythical Man-Month", 1);

        // A copy on the hold shelf, allocated a day ago
        ready(student2, "Sapiens", 1);

        Copy damaged = copiesByTitle.get("A Brief History of Time").get(2);
        damaged.setState(CopyState.WITHDRAWN);
        damaged.setWithdrawalReason(WithdrawalReason.DAMAGED);
        copies.save(damaged);

        // History: returned loans and closed reservations
        returned(student1, "Effective Java", 40, 30);
        returned(student2, "Clean Code", 35, 20);
        returned(student3, "The Little Prince", 25, 12);
        closed(student1, "Cosmos", ReservationStatus.CANCELLED, "cancelled by member", 15);
        closed(student2, "Frankenstein", ReservationStatus.EXPIRED, null, 20);
        closed(student3, "The Little Prince", ReservationStatus.FULFILLED, null, 30);

        log.info("Seeded synthetic data: {} members, {} items, {} copies, {} loans, {} reservations",
                members.count(), items.count(), copies.count(), loans.count(), reservations.count());
    }

    private Member member(String username, String pw, String name, MemberCategory category, Role role) {
        return members.save(new Member(username, pw, name, category, role));
    }

    private int title(int n, int copyCount, String isbn, String title, String author, String category, int year) {
        Item item = items.save(new Item(isbn, title, author, category, year));
        itemsByTitle.put(title, item);
        List<Copy> list = new java.util.ArrayList<>();
        for (int i = 0; i < copyCount; i++) {
            list.add(copies.save(new Copy(String.format("C-%04d", n++), item)));
        }
        copiesByTitle.put(title, list);
        return n;
    }

    private Instant daysAgo(long days) {
        return clock.instant().minus(Duration.ofDays(days));
    }

    private void loan(Member member, String title, int copyIndex, long loanedDaysAgo) {
        Copy copy = copiesByTitle.get(title).get(copyIndex);
        Instant loanedAt = daysAgo(loanedDaysAgo);
        loans.save(new Loan(copy, member, loanedAt, loanedAt.plus(Duration.ofDays(props.loanDays()))));
        copy.setState(CopyState.LOANED);
        copies.save(copy);
    }

    private void returned(Member member, String title, long loanedDaysAgo, long returnedDaysAgo) {
        Copy copy = copiesByTitle.get(title).get(copiesByTitle.get(title).size() - 1);
        Instant loanedAt = daysAgo(loanedDaysAgo);
        Loan loan = new Loan(copy, member, loanedAt, loanedAt.plus(Duration.ofDays(props.loanDays())));
        loan.markReturned(daysAgo(returnedDaysAgo));
        loans.save(loan);
    }

    private void waiting(Member member, String title, long createdDaysAgo) {
        reservations.save(new Reservation(itemsByTitle.get(title), member, daysAgo(createdDaysAgo)));
    }

    private void ready(Member member, String title, long allocatedDaysAgo) {
        Copy copy = copiesByTitle.get(title).get(0);
        Reservation r = new Reservation(itemsByTitle.get(title), member, daysAgo(allocatedDaysAgo + 4));
        r.setStatus(ReservationStatus.READY);
        r.setAssignedCopy(copy);
        r.setHoldUntil(daysAgo(allocatedDaysAgo).plus(Duration.ofDays(props.holdDays())));
        reservations.save(r);
        copy.setState(CopyState.RESERVED);
        copies.save(copy);
    }

    private void closed(Member member, String title, ReservationStatus status, String reason, long createdDaysAgo) {
        Reservation r = new Reservation(itemsByTitle.get(title), member, daysAgo(createdDaysAgo));
        r.setStatus(status);
        r.setCancelReason(reason);
        reservations.save(r);
    }
}
