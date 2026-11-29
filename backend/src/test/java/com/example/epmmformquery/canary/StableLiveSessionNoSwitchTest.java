package com.example.epmmformquery.canary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Stable switches a pilot to canary ONLY at login, never on a live session.
 *
 * This is the premise behind "a roster lag costs at most two hops"
 * ({@code CanaryTrackDeciderTest#rosterRemovalConvergesWithinTwoHops}): after an
 * eviction lands a user back on stable with a valid session, stable must not
 * consult the decider again on ordinary navigation, or a lagging roster turns
 * the bounded bounce into a loop. The decider test asserts it in a comment; this
 * one asserts it through the real filter chain.
 *
 * Positive control first: with the master switch on and the user on the roster,
 * the decider WOULD switch them — so the absence of a routing cookie below is
 * the "live session" rule, not a misconfigured test.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class StableLiveSessionNoSwitchTest {

    @TempDir static Path rosterDir;

    @DynamicPropertySource
    static void canaryOnWithPilotRoster(DynamicPropertyRegistry registry) throws IOException {
        Path roster = rosterDir.resolve("pilot-users.txt");
        Files.writeString(roster, "pilot\n");
        registry.add("app.canary.enabled", () -> "true");
        registry.add("app.canary.track", () -> "stable");
        registry.add("app.canary.roster-file", roster::toString);
    }

    @Autowired MockMvc mockMvc;
    @Autowired CanaryPilotRoster roster;
    @Autowired CanaryTrackDecider decider;

    @BeforeEach
    void loadRoster() {
        roster.reload();
    }

    @Test
    void positiveControlTheDeciderWouldSwitchThisPilotAtLogin() {
        assertThat(decider.decide("pilot", false)).isEqualTo(CanaryAction.SWITCH_TO_CANARY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/gui_epmmFormQuery/web/", "/gui_epmmFormQuery/rs/gui/ping"})
    void aLoggedInPilotOnStableGetsNoRoutingCookie(String path) throws Exception {
        List<String> setCookies = mockMvc.perform(get(path)
                        .header(HttpHeaders.ACCEPT, "text/html")
                        .with(oidcLogin().idToken(t -> t.claim("preferred_username", "pilot"))))
                .andReturn().getResponse().getHeaders(HttpHeaders.SET_COOKIE);

        assertThat(setCookies).noneMatch(c -> c.startsWith("canary="));
    }
}
