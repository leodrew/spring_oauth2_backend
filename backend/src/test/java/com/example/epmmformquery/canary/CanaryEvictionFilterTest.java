package com.example.epmmformquery.canary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The filter that makes the pilot roster an actual gate on the canary track.
 *
 * The first test is the important one. Sessions here are in-memory per pod, so
 * a user who was just switched over on stable always arrives at the canary pod
 * unauthenticated. If the filter evicted on "no identity resolved", every pilot
 * user would be bounced straight back to stable and the canary would be
 * unreachable — with no error anywhere to explain why.
 */
class CanaryEvictionFilterTest {

    @TempDir
    Path tempDir;

    /**
     * Log capture. An eviction is a deliberate act that, seen from outside,
     * looks exactly like a fault — the user just lands back on stable — so the
     * INFO line is the only thing telling an on-call engineer the two apart.
     * Asserting it inside the shared helpers means every case in this class
     * guards the logging, not only the named tests at the bottom.
     */
    private ch.qos.logback.classic.Logger filterLogger;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void captureFilterLogs() {
        filterLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(CanaryEvictionFilter.class);
        // Pinned, not inherited: whether an earlier @SpringBootTest in the same
        // surefire JVM has reconfigured logback must not decide this assertion.
        filterLogger.setLevel(Level.INFO);
        logs = new ListAppender<>();
        logs.start();
        filterLogger.addAppender(logs);
    }

    @AfterEach
    void releaseFilterLogs() {
        filterLogger.detachAppender(logs);
        filterLogger.setLevel(null);
        logs.stop();
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    // ---------------------------------------------------------------- setup

    private CanaryProperties props(String track, boolean enabled) {
        CanaryProperties p = new CanaryProperties();
        p.setTrack(track);
        p.setEnabled(enabled);
        p.setCookiePath("/gui_epmmFormQuery");
        p.setEntryPath("/gui_epmmFormQuery/web/");
        return p;
    }

    private CanaryEvictionFilter filterWithRoster(CanaryProperties p, String... rosterUsers)
            throws IOException {
        Path file = tempDir.resolve("pilot-users.txt");
        Files.writeString(file, String.join("\n", rosterUsers));
        p.setRosterFile(file);

        CanaryPilotRoster roster = new CanaryPilotRoster(p);
        roster.reload();

        return new CanaryEvictionFilter(new CanaryTrackDecider(p, roster), new CanaryCookies(p, "/gui_epmmFormQuery"), p);
    }

    /** A plain browser navigation carrying the routing cookie. */
    private MockHttpServletRequest navigationWithCookie() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/gui_epmmFormQuery/web/");
        req.addHeader("Sec-Fetch-Dest", "document");
        req.setCookies(new Cookie("canary", "always"));
        return req;
    }

    private void authenticateAs(String username) {
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken(username, "n/a", "ROLE_USER"));
    }

    private void assertPassedThrough(MockFilterChain chain, MockHttpServletResponse res) {
        assertThat(chain.getRequest()).as("request should reach the rest of the chain").isNotNull();
        assertThat(res.getRedirectedUrl()).isNull();
        // This filter runs on EVERY request the canary pod serves. Logging a
        // pass-through would bury the eviction lines it exists to surface.
        assertThat(logs.list).as("a passed-through request must log nothing").isEmpty();
    }

    private void assertEvicted(MockFilterChain chain, MockHttpServletResponse res) {
        assertThat(chain.getRequest()).as("request must NOT continue down the chain").isNull();
        assertThat(res.getRedirectedUrl()).isEqualTo("/gui_epmmFormQuery/web/");
        assertThat(res.getHeader("Set-Cookie"))
                .contains("canary=")
                .contains("Max-Age=0");
        assertThat(res.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(logs.list).as("an eviction must log exactly one line").hasSize(1);
        assertThat(logs.list.get(0).getLevel()).isEqualTo(Level.INFO);
    }

    /** The single eviction line, rendered the way it reaches the log. */
    private String loggedLine() {
        assertThat(logs.list).hasSize(1);
        return logs.list.get(0).getFormattedMessage();
    }

    // ------------------------------------------------------- the load-bearing case

    @Test
    void unauthenticatedRequestIsPassedThroughEvenWithoutARosterEntry() throws Exception {
        // No authentication in the context — exactly the state of the FIRST
        // request that lands on a canary pod after a cross-track switch.
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(navigationWithCookie(), res, chain);

        assertPassedThrough(chain, res);
    }

    @Test
    void anonymousRequestIsPassedThrough() throws Exception {
        Authentication anonymous = new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));
        SecurityContextHolder.getContext().setAuthentication(anonymous);

        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(navigationWithCookie(), res, chain);

        assertPassedThrough(chain, res);
    }

    // ------------------------------------------------------------ normal behaviour

    @Test
    void authenticatedPilotUserStaysOnCanary() throws Exception {
        authenticateAs("leo");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(navigationWithCookie(), res, chain);

        assertPassedThrough(chain, res);
    }

    @Test
    void authenticatedNonPilotUserIsEvicted() throws Exception {
        authenticateAs("someone-else");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(navigationWithCookie(), res, chain);

        assertEvicted(chain, res);
    }

    @Test
    void masterSwitchOffDrainsEvenAPilotUser() throws Exception {
        // The wind-down path: flip APP_CANARY_ENABLED to false and everyone
        // leaves on their next navigation, with no 503 and no scale-to-zero.
        authenticateAs("leo");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", false), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(navigationWithCookie(), res, chain);

        assertEvicted(chain, res);
    }

    // ------------------------------------------------------------- non-eviction cases

    @Test
    void filterIsInertOnStable() throws Exception {
        authenticateAs("someone-else");
        CanaryEvictionFilter filter = filterWithRoster(props("stable", true), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(navigationWithCookie(), res, chain);

        assertPassedThrough(chain, res);
    }

    @Test
    void requestWithoutTheCookieIsLeftAlone() throws Exception {
        authenticateAs("someone-else");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/gui_epmmFormQuery/web/");
        req.addHeader("Sec-Fetch-Dest", "document");

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);

        assertPassedThrough(chain, res);
    }

    @Test
    void theLeaveEndpointIsPassedThroughEvenForANonPilotUser() throws Exception {
        // The escape hatch clears the cookie itself. If this filter answered
        // first, which redirect a user got would depend on whether they were
        // still on the roster — and only the controller's path logs
        // cause=self-service, so the user-initiated exit would sometimes
        // disappear from the logs.
        authenticateAs("someone-else");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/gui_epmmFormQuery/canary/leave");
        req.addHeader("Sec-Fetch-Dest", "document");
        req.setCookies(new Cookie("canary", "always"));

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);

        assertPassedThrough(chain, res);
    }

    @Test
    void postIsNeverRedirected() throws Exception {
        // A 302 on a POST silently drops the request body.
        authenticateAs("someone-else");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/gui_epmmFormQuery/rs/save");
        req.addHeader("Sec-Fetch-Dest", "empty");
        req.setCookies(new Cookie("canary", "always"));

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);

        assertPassedThrough(chain, res);
    }

    @Test
    void xhrIsNeverRedirected() throws Exception {
        // The SPA would receive HTML where it expected JSON.
        authenticateAs("someone-else");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/gui_epmmFormQuery/rs/userinfo");
        req.addHeader("X-Requested-With", "XMLHttpRequest");
        req.setCookies(new Cookie("canary", "always"));

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);

        assertPassedThrough(chain, res);
    }

    @Test
    void fetchWithSecFetchDestEmptyIsNeverRedirected() throws Exception {
        // Modern fetch() does not send X-Requested-With; Sec-Fetch-Dest is what
        // separates it from a document navigation.
        authenticateAs("someone-else");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/gui_epmmFormQuery/rs/userinfo");
        req.addHeader("Sec-Fetch-Dest", "empty");
        req.addHeader("Accept", "application/json");
        req.setCookies(new Cookie("canary", "always"));

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);

        assertPassedThrough(chain, res);
    }

    @Test
    void oldBrowserWithoutSecFetchDestFallsBackToAcceptHeader() throws ServletException, IOException {
        authenticateAs("someone-else");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/gui_epmmFormQuery/web/");
        req.addHeader("Accept", "text/html,application/xhtml+xml");
        req.setCookies(new Cookie("canary", "always"));

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);

        assertEvicted(chain, res);
    }

    // ------------------------------------------------------------------ logging

    @Test
    void evictionIsLoggedOnceAtInfoNamingTheUserAndTheRoster() throws Exception {
        authenticateAs("someone-else");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(navigationWithCookie(), res, chain);

        assertEvicted(chain, res);
        // The "canary EVICT_TO_STABLE" prefix is shared with CanarySwitch on
        // purpose: one grep has to find both the login-time and the
        // navigation-time exit, or reading either alone makes the other look
        // like something that never happens.
        assertThat(loggedLine())
                .startsWith("canary EVICT_TO_STABLE: redirecting to /gui_epmmFormQuery/web/")
                .contains("user=someone-else")
                .contains("cause=roster-removal");
    }

    @Test
    void masterSwitchEvictionIsLoggedWithTheSwitchAsTheCause() throws Exception {
        // Same user, same roster, opposite cause. A wind-down evicts every
        // pilot user at once, and that burst must not read as someone having
        // emptied the roster file by mistake.
        authenticateAs("leo");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", false), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(navigationWithCookie(), res, chain);

        assertEvicted(chain, res);
        assertThat(loggedLine())
                .contains("user=leo")
                .contains("cause=master-switch-off");
    }

    @Test
    void passedThroughRequestLogsNothing() throws Exception {
        authenticateAs("leo");
        CanaryEvictionFilter filter = filterWithRoster(props("canary", true), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(navigationWithCookie(), res, chain);

        assertPassedThrough(chain, res);
        assertThat(logs.list).isEmpty();
    }
}
