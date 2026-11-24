package com.group35.library.nfr;

import static org.assertj.core.api.Assertions.assertThat;

import com.group35.library.domain.ReservationNotAllowedException;
import com.group35.library.repo.ItemRepository;
import com.group35.library.service.LoanService;
import com.group35.library.service.ReservationService;
import com.group35.library.service.ReturnService;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * NFR-01 (loan/return p95 &lt; 2 s) and NFR-02 (search p95 &lt; 3 s over 5 000 items), measured at
 * the <b>service layer</b> (no UI exists yet; web rendering is re-measured after LIB-32).
 *
 * <p>Scenarios, all on one Spring context with Flyway schema on H2 in-memory:
 * <ol>
 *   <li><b>S1 search baseline</b>: 200 sequential searches over the 50 fixed SRS terms.</li>
 *   <li><b>S2 loan/return stress</b>: 40 threads, one member each, borrow then return distinct
 *       copies for {@value #STRESS_ROUNDS} rounds, no think time (harsher than the SRS mix).</li>
 *   <li><b>S3 SRS reference mix</b> (NFR-01 conditions): 40 virtual users, 4 loan/return and
 *       36 search/reserve, think time 1-3 s uniform, duration {@code -Dnfr.mixed.seconds}
 *       (default 600 = the SRS 10 min), preceded by an unmeasured warm-up of the same mix for
 *       {@code -Dnfr.warmup.seconds} (default 120 = the SRS 2-minute warm-up).
 *       {@code /actuator/health} is polled over HTTP meanwhile.</li>
 * </ol>
 * Data set = SRS §6 reference data set (review PR-LIB-52 M-02): 5 000 items, 10 000 copies,
 * 2 000 members, 3 000 ACTIVE loans and 500 WAITING reservations at the start. 400 of the waiters
 * sit on items the S3 loan VUs return, so part of the S3 returns run the BR-05 allocation path
 * (copy RESERVED, reservation READY).
 * Results go to stdout and {@code target/nfr-report.md}. Run with {@code ./mvnw -Pnfr verify}.
 */
@Tag("nfr")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "library.seed=false",
        "library.scheduling.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:nfr;DB_CLOSE_DELAY=-1",
        "logging.level.org.hibernate=WARN"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PerformanceNfrIT {

    // ---- SRS thresholds and workload ---------------------------------------------------------
    static final long NFR01_P95_MS = 2_000;   // loan and return
    static final long NFR02_P95_MS = 3_000;   // search
    static final int ITEMS = 5_000;
    static final int COPIES_PER_ITEM = 2;
    static final int MEMBERS = 2_000;            // SRS §6 reference data set
    static final int ACTIVE_LOANS = 3_000;       // SRS §6 reference data set
    static final int WAITING_RESERVATIONS = 500; // SRS §6 reference data set
    static final int VIRTUAL_USERS = 40;
    static final int LOAN_VUS = 4;
    static final int SEARCH_VUS = VIRTUAL_USERS - LOAN_VUS;
    static final int SEARCHES_S1 = 200;
    static final int WARMUP = 20;
    static final int STRESS_ROUNDS = 25;
    static final int MIXED_SECONDS = Integer.getInteger("nfr.mixed.seconds", 600);
    static final int WARMUP_SECONDS = Integer.getInteger("nfr.warmup.seconds", 120); // SRS §6 warm-up
    static final int THINK_MIN_MS = Integer.getInteger("nfr.think.min.ms", 1_000);
    static final int THINK_MAX_MS = Integer.getInteger("nfr.think.max.ms", 3_000);
    static final double RESERVE_SHARE = 0.10;   // share of search/reserve VU iterations that reserve

    // Data layout (all ids explicit; members 1-based)
    static final int BUSY_ITEMS = 100;          // items 1..100: both copies on loan -> reservable
    static final int HOLDER_FIRST = 41;         // members 41..140 hold the busy copies
    static final int RESERVER_FIRST = 141;      // members 141..176 are the 36 search/reserve VUs
    static final int STRESS_ITEM_FIRST = 201;   // items 201..1200 for S2 (40 x 25 distinct)
    static final int MIXED_ITEM_FIRST = 1_201;  // items 1201..3200 for S3 loan VUs (4 x 500, cycled)
    static final int MIXED_ITEMS_PER_VU = 500;
    static final int BACKGROUND_ITEM_FIRST = 3_201; // items 3201..4600: both copies on loan (2 800 loans)
    static final int BACKGROUND_MEMBER_FIRST = 201;  // members 201..2000 hold the background loans (1-2 each)
    static final int WAITER_MEMBER_FIRST = 1_201;    // members 1201..1700 hold one WAITING reservation each
    static final int WAITER_STRIDE = 5;              // every 5th position of each loan VU's item range has a waiter

    static final String[] TITLE_WORDS = {"Software", "Engineering", "Algorithms", "Data", "Systems",
        "Networks", "Design", "Patterns", "Theory", "Practice", "Introduction", "Advanced", "Modern",
        "Distributed", "Database", "Security", "Learning", "Programming", "Analysis", "Architecture"};
    static final String[] AUTHORS = {"Yilmaz", "Kaya", "Demir", "Sahin", "Celik", "Aydin", "Ozturk",
        "Arslan", "Dogan", "Kilic", "Smith", "Johnson", "Brown", "Garcia", "Miller"};
    static final List<String> TERMS = buildTerms();

    @Autowired JdbcTemplate jdbc;
    @Autowired ItemRepository items;
    @Autowired LoanService loanService;
    @Autowired ReturnService returnService;
    @Autowired ReservationService reservationService;
    @LocalServerPort int port;

    static final List<String> REPORT_ROWS = Collections.synchronizedList(new ArrayList<>());
    static final List<String> REPORT_NOTES = Collections.synchronizedList(new ArrayList<>());
    static long seedMillis;

    /** 50 fixed terms (NFR-02): 20 title words, 15 author surnames, 15 ISBNs. */
    private static List<String> buildTerms() {
        List<String> terms = new ArrayList<>(List.of(TITLE_WORDS));
        terms.addAll(List.of(AUTHORS));
        for (int k = 0; k < 15; k++) {
            terms.add(isbn(1 + k * 331));
        }
        return List.copyOf(terms);
    }

    static String isbn(int itemId) {
        return String.format("97890%08d", itemId);
    }

    // ---- data -------------------------------------------------------------------------------

    @BeforeAll
    void seed() {
        long t0 = System.nanoTime();
        List<Object[]> itemRows = new ArrayList<>(ITEMS);
        List<Object[]> copyRows = new ArrayList<>(ITEMS * COPIES_PER_ITEM);
        for (int i = 1; i <= ITEMS; i++) {
            String title = TITLE_WORDS[i % TITLE_WORDS.length] + " "
                    + TITLE_WORDS[(i / 7) % TITLE_WORDS.length] + " Volume " + i;
            String author = "A. " + AUTHORS[i % AUTHORS.length] + " " + (i % 97);
            itemRows.add(new Object[] {i, isbn(i), title, author, "Synthetic", 1990 + i % 35});
            for (int c = 1; c <= COPIES_PER_ITEM; c++) {
                boolean busy = i <= BUSY_ITEMS;
                copyRows.add(new Object[] {copyId(i, c), String.format("NFR-%05d-%d", i, c), i,
                        busy ? "LOANED" : "AVAILABLE"});
            }
        }
        jdbc.batchUpdate("insert into items (id, isbn, title, author, category, publication_year) "
                + "values (?, ?, ?, ?, ?, ?)", itemRows);
        jdbc.batchUpdate("insert into copies (id, barcode, item_id, state, version) values (?, ?, ?, ?, 0)",
                copyRows);

        List<Object[]> memberRows = new ArrayList<>(MEMBERS);
        for (int m = 1; m <= MEMBERS; m++) {
            memberRows.add(new Object[] {m, "nfr" + m, "{noop}synthetic", "Synthetic Member " + m});
        }
        jdbc.batchUpdate("insert into members (id, username, password_hash, full_name, category, role, active) "
                + "values (?, ?, ?, ?, 'STUDENT', 'MEMBER', true)", memberRows);

        Instant now = Instant.now();
        List<Object[]> loanRows = new ArrayList<>();
        for (int i = 1; i <= BUSY_ITEMS; i++) {
            for (int c = 1; c <= COPIES_PER_ITEM; c++) {
                loanRows.add(new Object[] {copyId(i, c), HOLDER_FIRST + i - 1,
                        Timestamp.from(now), Timestamp.from(now.plus(Duration.ofDays(14)))});
            }
        }
        // Background loans up to the reference 3 000: both copies of items 3201.., spread round-robin
        // over members 201..2000 (members 201..1200 get 2 loans, 1201..2000 get 1; all below the limit 3).
        int backgroundLoans = ACTIVE_LOANS - loanRows.size();
        int backgroundMembers = MEMBERS - BACKGROUND_MEMBER_FIRST + 1;
        List<Object[]> loanedCopies = new ArrayList<>();
        for (int k = 0; k < backgroundLoans; k++) {
            int item = BACKGROUND_ITEM_FIRST + k / COPIES_PER_ITEM;
            long copy = copyId(item, 1 + k % COPIES_PER_ITEM);
            loanedCopies.add(new Object[] {copy});
            loanRows.add(new Object[] {copy, BACKGROUND_MEMBER_FIRST + k % backgroundMembers,
                    Timestamp.from(now.minus(Duration.ofDays(k % 14))),
                    Timestamp.from(now.plus(Duration.ofDays(14 - k % 14)))});
        }
        jdbc.batchUpdate("update copies set state = 'LOANED' where id = ?", loanedCopies);
        jdbc.batchUpdate("insert into loans (copy_id, member_id, loaned_at, due_at, status) "
                + "values (?, ?, ?, ?, 'ACTIVE')", loanRows);

        // 500 WAITING reservations, one per waiter member (each has 1 active loan, so eligible under BR-03):
        // 400 on every 5th item of the S3 loan VUs' ranges (those returns allocate, BR-05), 100 on busy items.
        List<Object[]> reservationRows = new ArrayList<>();
        int waiter = WAITER_MEMBER_FIRST;
        for (int v = 0; v < LOAN_VUS; v++) {
            for (int pos = 0; pos < MIXED_ITEMS_PER_VU; pos += WAITER_STRIDE) {
                reservationRows.add(new Object[] {MIXED_ITEM_FIRST + v * MIXED_ITEMS_PER_VU + pos, waiter++,
                        Timestamp.from(now.minus(Duration.ofHours(1)))});
            }
        }
        for (int i = 1; reservationRows.size() < WAITING_RESERVATIONS; i++) {
            reservationRows.add(new Object[] {i, waiter++, Timestamp.from(now.minus(Duration.ofHours(1)))});
        }
        jdbc.batchUpdate("insert into reservations (item_id, member_id, created_at, status) "
                + "values (?, ?, ?, 'WAITING')", reservationRows);
        seedMillis = (System.nanoTime() - t0) / 1_000_000;

        assertThat(jdbc.queryForObject("select count(*) from items", Long.class)).isEqualTo(ITEMS);
        assertThat(jdbc.queryForObject("select count(*) from copies", Long.class))
                .isEqualTo((long) ITEMS * COPIES_PER_ITEM);
        assertThat(jdbc.queryForObject("select count(*) from members", Long.class)).isEqualTo(MEMBERS);
        assertThat(jdbc.queryForObject("select count(*) from loans where status = 'ACTIVE'", Long.class))
                .isEqualTo(ACTIVE_LOANS);
        assertThat(jdbc.queryForObject("select count(*) from copies where state = 'LOANED'", Long.class))
                .isEqualTo(ACTIVE_LOANS);
        assertThat(jdbc.queryForObject("select count(*) from reservations where status = 'WAITING'", Long.class))
                .isEqualTo(WAITING_RESERVATIONS);
    }

    static long copyId(int itemId, int copyNo) {
        return (long) (itemId - 1) * COPIES_PER_ITEM + copyNo;
    }

    // ---- S1 ---------------------------------------------------------------------------------

    @Test
    @Order(1)
    @DisplayName("NFR-02 S1: 200 sequential searches over 5 000 items, p95 < 3 s")
    void searchBaseline() {
        for (int i = 0; i < WARMUP; i++) {
            search(TERMS.get(i % TERMS.size()));
        }
        List<Long> nanos = new ArrayList<>();
        long hits = 0;
        for (int i = 0; i < SEARCHES_S1; i++) {
            String term = TERMS.get(i % TERMS.size());
            long t0 = System.nanoTime();
            hits += search(term);
            nanos.add(System.nanoTime() - t0);
        }
        Stats s = Stats.of(nanos);
        report("S1 search, sequential", "NFR-02", s, NFR02_P95_MS, 0);
        REPORT_NOTES.add(String.format(Locale.ROOT, "S1: %d searches returned %d rows in total (avg %.0f per search).",
                SEARCHES_S1, hits, hits / (double) SEARCHES_S1));
        assertThat(hits).isPositive();
        assertThat(s.p95Ms()).isLessThan(NFR02_P95_MS);
    }

    private int search(String term) {
        return items.findByTitleContainingIgnoreCaseOrAuthorContainingIgnoreCaseOrIsbnContaining(term, term, term)
                .size();
    }

    // ---- S2 ---------------------------------------------------------------------------------

    @Test
    @Order(2)
    @DisplayName("NFR-01 S2: 40 threads borrow+return distinct copies, no think time, p95 < 2 s")
    void loanReturnStress() throws Exception {
        ConcurrentLinkedQueue<Long> borrowNanos = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Long> returnNanos = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(VIRTUAL_USERS);
        long wall0;
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int w = 0; w < VIRTUAL_USERS; w++) {
                final long memberId = w + 1;
                final int itemBase = STRESS_ITEM_FIRST + w * STRESS_ROUNDS;
                futures.add(pool.submit(() -> {
                    await(start);
                    for (int r = 0; r < STRESS_ROUNDS; r++) {
                        long copy = copyId(itemBase + r, 1);
                        try {
                            borrowNanos.add(timed(() -> loanService.borrow(copy, memberId)));
                            returnNanos.add(timed(() -> returnService.returnCopy(copy)));
                        } catch (Throwable e) {
                            errors.add(e);
                        }
                    }
                }));
            }
            wall0 = System.nanoTime();
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.MINUTES);
            }
        } finally {
            pool.shutdownNow();
        }
        long wallMs = (System.nanoTime() - wall0) / 1_000_000;

        List<Long> all = new ArrayList<>(borrowNanos);
        all.addAll(returnNanos);
        report("S2 borrow, 40 threads, no think", "NFR-01", Stats.of(borrowNanos), NFR01_P95_MS, 0);
        report("S2 return, 40 threads, no think", "NFR-01", Stats.of(returnNanos), NFR01_P95_MS, 0);
        report("S2 borrow+return combined", "NFR-01", Stats.of(all), NFR01_P95_MS, errors.size());
        REPORT_NOTES.add(String.format(Locale.ROOT, "S2: %d operations in %d ms wall time (%.0f ops/s); "
                + "unexpected exceptions: %d%s.", all.size(), wallMs, all.size() * 1000.0 / wallMs,
                errors.size(), errors.isEmpty() ? "" : " (first: " + errors.peek() + ")"));

        assertThat(errors).as("unexpected exceptions").isEmpty();
        assertThat(all).hasSize(VIRTUAL_USERS * STRESS_ROUNDS * 2);
        assertThat(Stats.of(all).p95Ms()).isLessThan(NFR01_P95_MS);
        assertThat(jdbc.queryForObject("select count(*) from loans where status = 'ACTIVE' and member_id <= 40",
                Long.class)).isZero();
    }

    // ---- S3 ---------------------------------------------------------------------------------

    @Test
    @Order(3)
    @DisplayName("NFR-01 + NFR-02 S3: SRS reference mix, 40 VUs (4 loan/return, 36 search/reserve), think 1-3 s")
    void srsReferenceMix() throws Exception {
        ConcurrentLinkedQueue<Long> borrowNanos = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Long> returnNanos = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Long> searchNanos = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Long> reserveNanos = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Long> healthNanos = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        int[] reserveRejected = new int[1];
        int[] healthUp = new int[1];
        int[] healthPolls = new int[1];
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicBoolean measuring = new AtomicBoolean(WARMUP_SECONDS == 0); // false during the warm-up
        CountDownLatch start = new CountDownLatch(1);
        long readyBefore = jdbc.queryForObject("select count(*) from reservations where status = 'READY'", Long.class);
        ExecutorService pool = Executors.newFixedThreadPool(VIRTUAL_USERS + 1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int v = 0; v < LOAN_VUS; v++) {
                final long memberId = v + 1;
                final int itemBase = MIXED_ITEM_FIRST + v * MIXED_ITEMS_PER_VU;
                futures.add(pool.submit(() -> {
                    await(start);
                    int r = 0;
                    while (running.get()) {
                        long copy = copyId(itemBase + (r++ % MIXED_ITEMS_PER_VU), 1);
                        try {
                            long b = timed(() -> loanService.borrow(copy, memberId));
                            if (measuring.get()) {
                                borrowNanos.add(b);
                            }
                            think();
                            long t = timed(() -> returnService.returnCopy(copy));
                            if (measuring.get()) {
                                returnNanos.add(t);
                            }
                        } catch (Throwable e) {
                            errors.add(e);
                        }
                        think();
                    }
                }));
            }
            for (int v = 0; v < SEARCH_VUS; v++) {
                final long memberId = RESERVER_FIRST + v;
                futures.add(pool.submit(() -> {
                    await(start);
                    ThreadLocalRandom rnd = ThreadLocalRandom.current();
                    while (running.get()) {
                        try {
                            if (rnd.nextDouble() < RESERVE_SHARE) {
                                long item = 1 + rnd.nextInt(BUSY_ITEMS);
                                long t0 = System.nanoTime();
                                boolean rejected = false;
                                try {
                                    reservationService.reserve(item, memberId);
                                } catch (ReservationNotAllowedException expected) {
                                    rejected = true;
                                }
                                long elapsed = System.nanoTime() - t0;
                                if (measuring.get()) {
                                    reserveNanos.add(elapsed);
                                    if (rejected) {
                                        synchronized (reserveRejected) { reserveRejected[0]++; }
                                    }
                                }
                            } else {
                                String term = TERMS.get(rnd.nextInt(TERMS.size()));
                                long elapsed = timed(() -> search(term));
                                if (measuring.get()) {
                                    searchNanos.add(elapsed);
                                }
                            }
                        } catch (Throwable e) {
                            errors.add(e);
                        }
                        think();
                    }
                }));
            }
            futures.add(pool.submit(() -> {
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                        .timeout(Duration.ofSeconds(5)).GET().build();
                await(start);
                while (running.get()) {
                    long t0 = System.nanoTime();
                    try {
                        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
                        healthNanos.add(System.nanoTime() - t0);
                        if (res.statusCode() == 200 && res.body().contains("\"UP\"")) {
                            healthUp[0]++;
                        }
                    } catch (IOException | InterruptedException e) {
                        healthNanos.add(System.nanoTime() - t0);
                    }
                    healthPolls[0]++;
                    sleep(5_000);
                }
            }));
            start.countDown();
            Thread.sleep(WARMUP_SECONDS * 1_000L); // SRS §6 warm-up: same mix, samples discarded
            measuring.set(true);
            Thread.sleep(MIXED_SECONDS * 1_000L);
            running.set(false);
            for (Future<?> f : futures) {
                f.get(2, TimeUnit.MINUTES);
            }
        } finally {
            running.set(false);
            pool.shutdownNow();
        }

        long allocated = jdbc.queryForObject("select count(*) from reservations where status = 'READY'", Long.class)
                - readyBefore;
        List<Long> loanReturn = new ArrayList<>(borrowNanos);
        loanReturn.addAll(returnNanos);
        report("S3 borrow (4 VUs)", "NFR-01", Stats.of(borrowNanos), NFR01_P95_MS, 0);
        report("S3 return (4 VUs)", "NFR-01", Stats.of(returnNanos), NFR01_P95_MS, 0);
        report("S3 borrow+return combined", "NFR-01", Stats.of(loanReturn), NFR01_P95_MS, errors.size());
        report("S3 search (36 VUs)", "NFR-02", Stats.of(searchNanos), NFR02_P95_MS, 0);
        report("S3 reserve (36 VUs, info)", "-", Stats.of(reserveNanos), 0, 0);
        report("S3 GET /actuator/health (info)", "-", Stats.of(healthNanos), 0, 0);
        REPORT_NOTES.add(String.format(Locale.ROOT, "S3: warm-up %d s (not measured), measured duration %d s, "
                + "think time %d-%d ms; reserve calls %d (%d rejected by BR-06 as expected business outcome); "
                + "returns that allocated the copy to a WAITING reservation (BR-05, warm-up + measured): %d; "
                + "health polls %d (whole run), UP %d; unexpected exceptions: %d%s.", WARMUP_SECONDS, MIXED_SECONDS,
                THINK_MIN_MS, THINK_MAX_MS, reserveNanos.size(), reserveRejected[0], allocated, healthPolls[0],
                healthUp[0], errors.size(), errors.isEmpty() ? "" : " (first: " + errors.peek() + ")"));

        assertThat(errors).as("unexpected exceptions").isEmpty();
        assertThat(loanReturn).isNotEmpty();
        assertThat(searchNanos).isNotEmpty();
        assertThat(Stats.of(loanReturn).p95Ms()).isLessThan(NFR01_P95_MS);
        assertThat(Stats.of(searchNanos).p95Ms()).isLessThan(NFR02_P95_MS);
        assertThat(healthUp[0]).isEqualTo(healthPolls[0]);
        assertThat(allocated).as("some S3 returns ran the BR-05 allocation path").isPositive();
    }

    // ---- helpers ----------------------------------------------------------------------------

    private static long timed(Supplier<?> call) {
        long t0 = System.nanoTime();
        call.get();
        return System.nanoTime() - t0;
    }

    private static void think() {
        sleep(ThreadLocalRandom.current().nextInt(THINK_MIN_MS, THINK_MAX_MS + 1));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    record Stats(int count, double p50Ms, double p95Ms, double maxMs) {
        static Stats of(java.util.Collection<Long> nanos) {
            List<Long> sorted = new ArrayList<>(nanos);
            Collections.sort(sorted);
            if (sorted.isEmpty()) {
                return new Stats(0, 0, 0, 0);
            }
            return new Stats(sorted.size(), ms(nearestRank(sorted, 50)), ms(nearestRank(sorted, 95)),
                    ms(sorted.get(sorted.size() - 1)));
        }

        /** Nearest-rank percentile: the smallest value with at least p % of samples at or below it. */
        static long nearestRank(List<Long> sorted, int p) {
            int rank = (int) Math.ceil(p / 100.0 * sorted.size());
            return sorted.get(Math.max(0, rank - 1));
        }

        static double ms(long nanos) {
            return nanos / 1_000_000.0;
        }
    }

    private static void report(String scenario, String nfr, Stats s, long thresholdMs, int errors) {
        String verdict = thresholdMs == 0 ? "info"
                : (s.count() > 0 && s.p95Ms() < thresholdMs && errors == 0 ? "PASS" : "FAIL");
        REPORT_ROWS.add(String.format(Locale.ROOT, "| %-34s | %-6s | %6d | %9.2f | %9.2f | %9.2f | %9s | %-4s |",
                scenario, nfr, s.count(), s.p50Ms(), s.p95Ms(), s.maxMs(),
                thresholdMs == 0 ? "-" : "< " + thresholdMs, verdict));
    }

    @AfterAll
    void writeReport() throws IOException {
        StringBuilder md = new StringBuilder();
        md.append("# NFR performance report (generated by PerformanceNfrIT)\n\n");
        md.append("Generated: ").append(Instant.now()).append("  \n");
        md.append(String.format(Locale.ROOT, "Data (SRS §6 reference data set): %d items, %d copies, %d members, "
                + "%d ACTIVE loans, %d WAITING reservations at start (seeded by JDBC batch in %d ms); "
                + "H2 in-memory + Flyway; service layer only (no HTTP/UI except the health poll).  %n",
                ITEMS, ITEMS * COPIES_PER_ITEM, MEMBERS, ACTIVE_LOANS, WAITING_RESERVATIONS, seedMillis));
        md.append(String.format(Locale.ROOT, "JVM: %s %s (%s); S3 warm-up %d s, measured %d s.%n%n",
                System.getProperty("java.vm.name"), System.getProperty("java.version"),
                System.getProperty("java.vendor"), WARMUP_SECONDS, MIXED_SECONDS));
        md.append("Res column: service-layer p95 against the SRS limit. This is a service-layer indicator, not a "
                + "verification of NFR-01/NFR-02 (server response time over HTTP; pending LIB-32b, re-measurement "
                + "ticket LIB-54).\n\n");
        md.append("| Scenario                           | NFR    |  Count |  p50 (ms) |  p95 (ms) |  max (ms) | p95 limit | Res  |\n");
        md.append("|------------------------------------|--------|--------|-----------|-----------|-----------|-----------|------|\n");
        REPORT_ROWS.forEach(r -> md.append(r).append('\n'));
        md.append('\n');
        REPORT_NOTES.forEach(n -> md.append("- ").append(n).append('\n'));
        String text = md.toString();
        System.out.println("\n" + text);
        Path out = Path.of("target", "nfr-report.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, text);
    }
}
