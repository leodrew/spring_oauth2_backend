package com.example.epmmformquery.canary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;

import com.example.epmmformquery.security.LoginSuccessHandler;

import jakarta.servlet.http.Cookie;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the interaction that is easiest to break by accident: canary routing
 * must not cost us the ea_login_hint cookie.
 *
 * Wiring canary switching as a SECOND oauth2Login success handler would replace
 * LoginSuccessHandler, and with it the hint cookie that SilentAuthRequestResolver
 * needs to add prompt=none. Nothing would fail — users would just start seeing a
 * Keycloak login form on every expired session. These tests assert the cookie is
 * present on BOTH branches.
 */
class LoginSuccessHandlerCanaryTest {

    @TempDir
    Path tempDir;

    private static final String HINT = "ea_login_hint";

    private CanaryProperties props(String track, boolean enabled) {
        CanaryProperties p = new CanaryProperties();
        p.setTrack(track);
        p.setEnabled(enabled);
        p.setCookiePath("/gui_epmmFormQuery");
        p.setEntryPath("/gui_epmmFormQuery/web/");
        return p;
    }

    private LoginSuccessHandler handler(CanaryProperties p, String... rosterUsers) throws IOException {
        Path file = tempDir.resolve("pilot-users.txt");
        Files.writeString(file, String.join("\n", rosterUsers));
        p.setRosterFile(file);

        CanaryPilotRoster roster = new CanaryPilotRoster(p);
        roster.reload();

        CanarySwitch canarySwitch = new CanarySwitch(
                new CanaryTrackDecider(p, roster), new CanaryCookies(p), p);

        return new LoginSuccessHandler(
                new HttpSessionRequestCache(), "/gui_epmmFormQuery/web/",
                null, HINT, 2592000, "/gui_epmmFormQuery", true, canarySwitch);
    }

    /**
     * MockHttpServletResponse.getHeader() returns only the FIRST Set-Cookie,
     * and the hint cookie is always written before the canary one — so these
     * assertions have to look at every Set-Cookie header, not just one.
     */
    private static List<String> setCookies(MockHttpServletResponse res) {
        return res.getHeaders("Set-Cookie");
    }

    private Authentication authAs(String preferredUsername) {
        OidcIdToken idToken = new OidcIdToken("id-token",
                Instant.now(), Instant.now().plusSeconds(300),
                Map.of("sub", "6f1e6b2c-0000-4a11-9d33-abcdef123456",
                       "preferred_username", preferredUsername));
        DefaultOidcUser user = new DefaultOidcUser(
                List.of(new SimpleGrantedAuthority("OIDC_USER")), idToken, "sub");
        return new OAuth2AuthenticationToken(user, user.getAuthorities(), "keycloak");
    }

    // ------------------------------------------------------------------------

    @Test
    void hintCookieIsStillSetWhenTheUserIsSwitchedToCanary() throws Exception {
        LoginSuccessHandler handler = handler(props("stable", true), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        handler.onAuthenticationSuccess(
                new MockHttpServletRequest("GET", "/gui_epmmFormQuery/web/"), res, authAs("leo"));

        // The switch happened...
        assertThat(res.getRedirectedUrl()).isEqualTo("/gui_epmmFormQuery/web/");
        assertThat(setCookies(res)).anyMatch(c -> c.contains("canary=always"));
        assertThat(res.getHeader("Cache-Control")).isEqualTo("no-store");

        // ...and silent re-auth still works on the pod we land on.
        Cookie hint = res.getCookie(HINT);
        assertThat(hint).as("ea_login_hint must survive a canary switch").isNotNull();
        assertThat(hint.getValue()).isEqualTo("1");
        assertThat(hint.isHttpOnly()).isTrue();
    }

    @Test
    void hintCookieIsSetOnTheOrdinaryNoOpPath() throws Exception {
        LoginSuccessHandler handler = handler(props("stable", true), "someone-else");

        MockHttpServletResponse res = new MockHttpServletResponse();
        handler.onAuthenticationSuccess(
                new MockHttpServletRequest("GET", "/gui_epmmFormQuery/web/"), res, authAs("leo"));

        assertThat(setCookies(res)).noneMatch(c -> c.contains("canary="));
        assertThat(res.getCookie(HINT)).isNotNull();
    }

    @Test
    void nonPilotUserIsLeftOnStable() throws Exception {
        LoginSuccessHandler handler = handler(props("stable", true), "someone-else");

        MockHttpServletResponse res = new MockHttpServletResponse();
        handler.onAuthenticationSuccess(
                new MockHttpServletRequest("GET", "/gui_epmmFormQuery/web/"), res, authAs("leo"));

        // Falls through to the saved-request flow, which lands on the default target.
        assertThat(res.getRedirectedUrl()).isEqualTo("/gui_epmmFormQuery/web/");
        assertThat(setCookies(res)).noneMatch(c -> c.contains("canary=always"));
    }

    @Test
    void disabledCanaryNeverIssuesTheCookieEvenForARosteredUser() throws Exception {
        // Master switch off is the default. A stable pod issuing cookies while
        // the canary sits at replicas 0 would strand users on a 503.
        LoginSuccessHandler handler = handler(props("stable", false), "leo");

        MockHttpServletResponse res = new MockHttpServletResponse();
        handler.onAuthenticationSuccess(
                new MockHttpServletRequest("GET", "/gui_epmmFormQuery/web/"), res, authAs("leo"));

        assertThat(setCookies(res)).noneMatch(c -> c.contains("canary=always"));
        assertThat(res.getCookie(HINT)).isNotNull();
    }

    @Test
    void alreadySwitchedUserIsNotRedirectedAgain() throws Exception {
        // Loop guard: cookie already present on the stable track means the
        // browser is mid-transition, not that another 302 is needed.
        LoginSuccessHandler handler = handler(props("stable", true), "leo");

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/gui_epmmFormQuery/web/");
        req.setCookies(new Cookie("canary", "always"));

        MockHttpServletResponse res = new MockHttpServletResponse();
        handler.onAuthenticationSuccess(req, res, authAs("leo"));

        assertThat(setCookies(res)).noneMatch(c -> c.contains("canary=always"));
        assertThat(res.getCookie(HINT)).isNotNull();
    }

    @Test
    void canaryPodEvictsARemovedUserAtLoginAndKeepsTheHintCookie() throws Exception {
        // Drain path when a user re-authenticates on the canary pod after being
        // taken off the roster.
        LoginSuccessHandler handler = handler(props("canary", true), "someone-else");

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/gui_epmmFormQuery/web/");
        req.setCookies(new Cookie("canary", "always"));

        MockHttpServletResponse res = new MockHttpServletResponse();
        handler.onAuthenticationSuccess(req, res, authAs("leo"));

        assertThat(setCookies(res)).anyMatch(c -> c.startsWith("canary=") && c.contains("Max-Age=0"));
        assertThat(res.getRedirectedUrl()).isEqualTo("/gui_epmmFormQuery/web/");
        assertThat(res.getCookie(HINT)).isNotNull();
    }
}
