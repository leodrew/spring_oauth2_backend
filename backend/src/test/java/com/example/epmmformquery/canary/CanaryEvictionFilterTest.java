package com.example.epmmformquery.canary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

        return new CanaryEvictionFilter(new CanaryTrackDecider(p, roster), new CanaryCookies(p), p);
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
    }

    private void assertEvicted(MockFilterChain chain, MockHttpServletResponse res) {
        assertThat(chain.getRequest()).as("request must NOT continue down the chain").isNull();
        assertThat(res.getRedirectedUrl()).isEqualTo("/gui_epmmFormQuery/web/");
        assertThat(res.getHeader("Set-Cookie"))
                .contains("canary=")
                .contains("Max-Age=0");
        assertThat(res.getHeader("Cache-Control")).isEqualTo("no-store");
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
}
