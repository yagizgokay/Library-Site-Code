package com.group35.library.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.group35.library.domain.Copy;
import com.group35.library.domain.Item;
import com.group35.library.domain.Member;
import com.group35.library.domain.MemberCategory;
import com.group35.library.domain.Role;
import com.group35.library.repo.CopyRepository;
import com.group35.library.repo.ItemRepository;
import com.group35.library.repo.MemberRepository;
import jakarta.servlet.RequestDispatcher;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * LIB-58 regression guards for the visual redesign: every page renders inside the shared layout,
 * highlights its own section, loads nothing from a CDN, and shows no element the scope excludes
 * (fines, ratings, seat occupancy, self-registration; RC-10, D-15, CR-03 deferred).
 * Written after the redesign, so these are regression guards, not RED tests (DoD v1.1).
 * The review fixes (PR-LIB-58 M-01, M-02, m-01..m-05) added assertions test-first: 403/404 status, anonymous
 * navigation, product name, case-insensitive scope guard on the visible text, {@code aria-hidden} on every icon,
 * a {@code <label for>} for every visible form control, and the NFR-04/NFR-07 rules in {@code app.css}.
 * BR-12 (members never see who holds a copy) is asserted by {@code AcceptanceMemberIT}, not repeated here.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"library.seed=false", "library.scheduling.enabled=false"})
class PageLayoutIT {

    private static final Pattern EXTERNAL_RESOURCE =
            Pattern.compile("<(script|link|img)\\b[^>]*\\b(src|href)=\"(https?:)?//", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTIVE_NAV = Pattern.compile("aria-current=\"page\"[^>]*>(.*?)</a>", Pattern.DOTALL);
    private static final Pattern OUT_OF_SCOPE = Pattern.compile(
            "\\b(fines?|ratings?|occupancy|seats?|sign up|sign-up|register|registration|create account)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ICON_TAG = Pattern.compile("<svg\\b[^>]*\\bclass=\"ic\"[^>]*>");
    private static final Pattern FORM_CONTROL = Pattern.compile("<(input|select|textarea)\\b[^>]*>");
    private static final Pattern ID_ATTR = Pattern.compile("\\bid=\"([^\"]+)\"");

    @Autowired MockMvc mvc;
    @Autowired MemberRepository members;
    @Autowired ItemRepository items;
    @Autowired CopyRepository copies;

    Member member;
    Member librarian;
    Item item;
    Copy copy;

    @BeforeEach
    void rows() {
        member = members.save(new Member("ui-member", "{noop}x", "Uma Interface", MemberCategory.STUDENT, Role.MEMBER));
        librarian = members.save(new Member("ui-librarian", "{noop}x", "Lou Interface", MemberCategory.ACADEMIC, Role.LIBRARIAN));
        item = items.save(new Item("9780000005801", "UI Layout Title", "Ada Author", "Layout", 2024));
        copy = copies.save(new Copy("UI-0001", item));
    }

    @AfterEach
    void cleanup() {
        copies.delete(copy);
        items.delete(item);
        members.delete(member);
        members.delete(librarian);
    }

    @ParameterizedTest(name = "{0} as {1}")
    @DisplayName("LIB-58 AC1/AC3: each page renders in the shared layout with its section highlighted")
    @CsvSource({
            "/,               member,    Home",
            "/catalog,        member,    Catalogue",
            "/catalog/ITEM,   member,    Catalogue",
            "/me,             member,    My Library",
            "/,               librarian, Home",
            "/catalog,        librarian, Catalogue",
            "/librarian,      librarian, Circulation Desk",
            "/librarian/loans, librarian, Circulation Desk",
            "/librarian/holds, librarian, Circulation Desk",
    })
    void pageUsesSharedLayout(String path, String who, String activeSection) throws Exception {
        String html = page(path.replace("ITEM", item.getId().toString()), who.equals("member") ? member : librarian);

        assertSharedLayout(html);
        Matcher active = ACTIVE_NAV.matcher(html);
        assertThat(active.find()).as("one nav link is marked aria-current=page").isTrue();
        assertThat(active.group(1)).contains(activeSection);
        assertThat(active.find()).as("only one nav link is current").isFalse();
    }

    @Test
    @DisplayName("LIB-58: navigation shows each role only its own sections")
    void navigationFollowsRole() throws Exception {
        String asMember = page("/", member);
        assertThat(asMember).contains("href=\"/me\"").doesNotContain("href=\"/librarian\"");

        String asLibrarian = page("/", librarian);
        assertThat(asLibrarian).contains("href=\"/librarian\"").doesNotContain("href=\"/me\"");
    }

    @Test
    @DisplayName("LIB-58: the sign-in page renders for anonymous users with the shared layout and no member links")
    void loginPageForAnonymousUser() throws Exception {
        String html = mvc.perform(get("/login")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertSharedLayout(html);
        assertThat(html).contains("name=\"username\"", "name=\"password\"", "Sign In")
                .doesNotContain("href=\"/catalog\"", "href=\"/me\"", "Log out");
        assertThat(html).as("Home needs sign-in, so it is not offered to anonymous users (PR-LIB-58 m-05)")
                .doesNotContain(" Home</a>");
    }

    @Test
    @DisplayName("LIB-58: the 404 page keeps the layout, says Not found and shows no internal details")
    void notFoundPageUsesLayout() throws Exception {
        String html = mvc.perform(get("/catalog/999999").with(as(member)))
                .andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();

        assertSharedLayout(html);
        assertThat(html).contains("Not found", "That title or reservation does not exist.")
                .doesNotContain("Exception", "NOT_FOUND");
    }

    @Test
    @DisplayName("LIB-58: the 403 page for a member on a librarian page keeps the layout and says Not allowed")
    void forbiddenPageUsesLayout() throws Exception {
        mvc.perform(get("/librarian").with(as(member)).accept(MediaType.TEXT_HTML))
                .andExpect(status().isForbidden());
        // MockMvc has no servlet container, so the container's error dispatch to /error is done by hand,
        // with the request attributes Tomcat sets for sendError(403).
        String html = mvc.perform(get("/error").with(as(member)).accept(MediaType.TEXT_HTML)
                        .requestAttr(RequestDispatcher.ERROR_STATUS_CODE, 403)
                        .requestAttr(RequestDispatcher.ERROR_REQUEST_URI, "/librarian"))
                .andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString();

        assertSharedLayout(html);
        assertThat(html).contains("Not allowed", "This page is not available to your account.")
                .doesNotContain("Exception", "FORBIDDEN");
    }

    @Test
    @DisplayName("LIB-58 AC4 / NFR-04 / NFR-07: app.css keeps 16 px body text and a visible focus indicator")
    void stylesheetKeepsReadabilityAndFocusRules() throws Exception {
        String css = mvc.perform(get("/css/app.css")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Matcher body = Pattern.compile("(?m)^body\\s*\\{([^}]*)}").matcher(css);
        assertThat(body.find()).as("app.css has a body rule").isTrue();
        assertThat(body.group(1)).as("body text is 16 px (1rem), NFR-07").containsPattern("font-size:\\s*(1rem|16px)");
        assertThat(css).as("no outline removed without a replacement, NFR-04")
                .doesNotContainPattern("outline:\\s*(none|0)\\b");
        Matcher focus = Pattern.compile("([^{}]*):focus-visible\\s*\\{([^}]*)}").matcher(css);
        assertThat(focus.find()).as("a :focus-visible rule exists").isTrue();
        assertThat(focus.group(2)).as("focus outline is a 3 px solid ring").containsPattern("outline:\\s*3px solid");
        assertThat(focus.group(0)).as("the first focus rule covers inputs, selects, buttons and links")
                .contains("input:focus-visible", "select:focus-visible", "button:focus-visible", "a:focus-visible");
        Matcher wrap = Pattern.compile("(?m)^\\.table-wrap\\s*\\{([^}]*)}").matcher(css);
        assertThat(wrap.find()).as("app.css has a .table-wrap rule").isTrue();
        assertThat(wrap.group(1)).as(".table-wrap contains absolutely positioned visually-hidden headers (PR-LIB-58 M-03)")
                .containsPattern("position:\\s*relative");
        Matcher hidden = Pattern.compile("(?m)^\\.visually-hidden\\s*\\{([^}]*)}").matcher(css);
        assertThat(hidden.find()).as("app.css has a .visually-hidden rule").isTrue();
        assertThat(hidden.group(1)).as("visually-hidden uses the clip-path pattern (PR-LIB-58 M-03)")
                .containsPattern("clip-path:\\s*inset\\(50%\\)").containsPattern("white-space:\\s*nowrap")
                .containsPattern("width:\\s*1px").containsPattern("height:\\s*1px").containsPattern("margin:\\s*-1px");
    }

    private String page(String path, Member who) throws Exception {
        return mvc.perform(get(path).with(as(who))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private static void assertSharedLayout(String html) {
        assertThat(html).as("shared top bar and stylesheet")
                .contains("class=\"topbar\"", "/css/app.css", "class=\"site-footer\"");
        assertThat(html).as("product name as in the SRS title (PR-LIB-58 m-01)")
                .contains("· Library Site</title>", "</svg> Library Site</a>").doesNotContain("Library System");
        assertThat(html).as("inline SVG icons from fragments/icons.html").contains("<svg class=\"ic\"");
        assertThat(EXTERNAL_RESOURCE.matcher(html).find()).as("no script, stylesheet or image from another host").isFalse();

        String visibleText = html.replaceAll("(?s)<(script|style)\\b.*?</\\1>", " ").replaceAll("(?s)<[^>]*>", " ");
        Matcher outOfScope = OUT_OF_SCOPE.matcher(visibleText);
        assertThat(outOfScope.find() ? outOfScope.group() : null)
                .as("no out-of-scope UI in the visible text (RC-10, D-15)").isNull();

        Matcher icon = ICON_TAG.matcher(html);
        while (icon.find()) {
            assertThat(icon.group()).as("decorative icon is hidden from assistive technology")
                    .contains("aria-hidden=\"true\"", "focusable=\"false\"");
        }
        Matcher control = FORM_CONTROL.matcher(html);
        while (control.find()) {
            String tag = control.group();
            if (tag.contains("type=\"hidden\"")) {
                continue;
            }
            Matcher id = ID_ATTR.matcher(tag);
            assertThat(id.find()).as("visible form control has an id: %s", tag).isTrue();
            assertThat(html).as("visible form control has a <label for>: %s", tag).contains("for=\"" + id.group(1) + "\"");
        }
    }

    private static RequestPostProcessor as(Member m) {
        return user(m.getUsername()).roles(m.getRole().name());
    }
}
