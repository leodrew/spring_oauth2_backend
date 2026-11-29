package com.example.epmmformquery.web;

import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * The ping is the one curl an operator runs to answer two questions at once:
 * "does the prefixed path resolve to this app at all?" and "which track
 * answered?". It is permitAll in SecurityConfig, so it must work with no login
 * — and because it is the thing people hit in a loop while debugging routing,
 * it must never mint a session: every anonymous session is per-pod memory,
 * and on canary a session cookie would muddy exactly the affinity question
 * being debugged.
 *
 * Both tracks are exercised because the body is only useful if it reports the
 * value actually bound from APP_TRACK, not a hard-coded default.
 */
class PingControllerTest {

    private static final String PING = "/gui_epmmFormQuery/rs/gui/ping";

    // Explicit track=stable, although it is the default: it gives this class
    // its OWN cached context. spring-security-test's csrf() post-processor
    // (CsrfConfigTest) permanently swaps the shared context's CsrfFilter
    // repository for one backed by HttpSessionCsrfTokenRepository, so in the
    // full suite the shared context mints a session on every request — a
    // test-harness artifact that production never sees, and that would make
    // the sessionless assertion below order-dependent.
    @Nested
    @SpringBootTest(properties = "app.canary.track=stable")
    @AutoConfigureMockMvc
    @ActiveProfiles("test")
    class OnStable {

        @Autowired MockMvc mockMvc;

        @Test
        void answersOkAndNamesTheStableTrackWithoutLogin() throws Exception {
            assertPing(mockMvc, "stable");
        }
    }

    @Nested
    @SpringBootTest(properties = "app.canary.track=canary")
    @AutoConfigureMockMvc
    @ActiveProfiles("test")
    class OnCanary {

        @Autowired MockMvc mockMvc;

        @Test
        void answersOkAndNamesTheCanaryTrackWithoutLogin() throws Exception {
            assertPing(mockMvc, "canary");
        }
    }

    private static void assertPing(MockMvc mockMvc, String expectedTrack) throws Exception {
        MvcResult result = mockMvc.perform(get(PING)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(MediaType.parseMediaType(result.getResponse().getContentType())
                .isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        assertThat(result.getResponse().getContentAsString())
                .isEqualTo("{\"status\":\"ok\",\"track\":\"" + expectedTrack + "\"}");
        // A cached ping answers "which track?" with whichever track answered
        // first — the one question it exists to answer honestly.
        assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");

        // Sessionless: no HttpSession created, and no session cookie set.
        // getHeaders(), not getHeader(): the first Set-Cookie is XSRF-TOKEN.
        assertThat(result.getRequest().getSession(false)).isNull();
        List<String> setCookies = result.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).noneMatch(c -> c.contains("JSESSIONID"));
    }
}
