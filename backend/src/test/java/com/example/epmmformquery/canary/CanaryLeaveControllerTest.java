package com.example.epmmformquery.canary;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import jakarta.servlet.http.Cookie;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The escape hatch: one URL a pilot user can type to get back to stable.
 *
 * WHY THIS EXISTS AT ALL. Every other way off the canary track needs something
 * to still be working — the roster has to be edited and re-read, or the master
 * switch flipped, or the user has to run a bookmarklet. A canary frontend that
 * fails to boot leaves the user staring at a blank page with none of those
 * available to them, still holding a cookie that pins every retry to the same
 * broken pod. This endpoint is server-rendered, needs no JavaScript, and needs
 * no login, so it keeps working when the thing it rescues you from does not.
 *
 * That is also why the unauthenticated case below is a real test and not a
 * formality: if this path ever falls out of the permitAll list it answers with
 * a redirect to Keycloak instead, and a user whose session died on a broken
 * canary can no longer leave it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CanaryLeaveControllerTest {

    private static final String LEAVE = "/gui_epmmFormQuery/canary/leave";
    private static final String ENTRY = "/gui_epmmFormQuery/web/";

    @Autowired MockMvc mockMvc;
    @Autowired CanaryCookies cookies;

    @Test
    void redirectsToTheConfiguredEntryPath() throws Exception {
        // Not the saved request and not the referrer: both were resolved
        // against the canary build, which is exactly what the user is leaving.
        mockMvc.perform(get(LEAVE).with(oauth2Login()).cookie(new Cookie("canary", "always")))
                .andExpect(status().isFound())
                .andExpect(result -> assertThat(result.getResponse().getRedirectedUrl())
                        .isEqualTo(ENTRY));
    }

    @Test
    void expiresTheRoutingCookie() throws Exception {
        MvcResult result = mockMvc.perform(
                        get(LEAVE).with(oauth2Login()).cookie(new Cookie("canary", "always")))
                .andReturn();

        assertThat(canarySetCookie(result))
                .contains("Max-Age=0")
                .contains("Path=/gui_epmmFormQuery");
    }

    @Test
    void clearedCookieCarriesTheSameAttributesAsTheIssuedOne() throws Exception {
        // A Set-Cookie only replaces an existing cookie when name, Path and
        // Domain match; a mismatch adds a SECOND cookie and leaves the
        // original in place, so the user appears to leave and is still routed
        // to canary on the next request. Nothing reports that — which is why
        // this endpoint must go through CanaryCookies.clear() rather than
        // building its own header.
        MvcResult result = mockMvc.perform(
                        get(LEAVE).with(oauth2Login()).cookie(new Cookie("canary", "always")))
                .andReturn();

        String issued = cookies.issue();
        String cleared = canarySetCookie(result);

        for (String attribute : new String[] { "Path=/gui_epmmFormQuery", "Secure", "SameSite=Lax" }) {
            assertThat(issued).as("precondition: issue() carries %s", attribute).contains(attribute);
            assertThat(cleared).as("clear() must carry %s too", attribute).contains(attribute);
        }
    }

    @Test
    void responseIsNotCacheable() throws Exception {
        // A cached 302 would pin the browser to a routing decision it has
        // already reversed, and the escape hatch would work exactly once.
        mockMvc.perform(get(LEAVE).with(oauth2Login()).cookie(new Cookie("canary", "always")))
                .andExpect(result -> assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL))
                        .isEqualTo("no-store"));
    }

    @Test
    void isIdempotentWhenNoRoutingCookieIsPresent() throws Exception {
        // Users bookmark this and hit it from stable, or hit it twice. Both
        // must be a plain redirect, not an error.
        mockMvc.perform(get(LEAVE).with(oauth2Login()))
                .andExpect(status().isFound())
                .andExpect(result -> assertThat(result.getResponse().getRedirectedUrl())
                        .isEqualTo(ENTRY));
    }

    @Test
    void worksWithoutAuthenticationInsteadOfRedirectingToKeycloak() throws Exception {
        // The whole point of the escape hatch: a dead session on a broken
        // canary must not stand between the user and the way out. A 401 or a
        // redirect carrying /oauth2/authorization means this path lost its
        // permitAll entry.
        mockMvc.perform(get(LEAVE).cookie(new Cookie("canary", "always")))
                .andExpect(status().isFound())
                .andExpect(result -> assertThat(result.getResponse().getRedirectedUrl())
                        .isEqualTo(ENTRY));
    }

    /**
     * The canary Set-Cookie, of the several the response carries.
     *
     * getHeader() returns only the FIRST Set-Cookie, which here is the CSRF
     * cookie — asserting against that silently tests the wrong header.
     */
    private String canarySetCookie(MvcResult result) {
        List<String> canaryCookies = result.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(header -> header.startsWith("canary="))
                .toList();
        assertThat(canaryCookies).as("exactly one canary Set-Cookie").hasSize(1);
        return canaryCookies.get(0);
    }
}
