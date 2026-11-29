package com.example.epmmformquery.canary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/** Every row of the decision table in CanaryTrackDecider's javadoc. */
class CanaryTrackDeciderTest {

    @TempDir
    Path tempDir;

    private CanaryTrackDecider decider(boolean enabled, String track) throws IOException {
        CanaryProperties props = new CanaryProperties();
        props.setEnabled(enabled);
        props.setTrack(track);

        Path file = tempDir.resolve("pilot-users.txt");
        Files.writeString(file, "leo\n");
        props.setRosterFile(file);

        CanaryPilotRoster roster = new CanaryPilotRoster(props);
        roster.reload();

        return new CanaryTrackDecider(props, roster);
    }

    @ParameterizedTest(name = "enabled={0} track={1} user={2} cookie={3} -> {4}")
    @CsvSource({
            // master switch off
            "false, canary, leo,          true,  EVICT_TO_STABLE",
            "false, canary, someone-else, true,  EVICT_TO_STABLE",
            "false, canary, leo,          false, NONE",
            "false, stable, leo,          true,  NONE",
            "false, stable, leo,          false, NONE",

            // switch on, stable pod
            "true,  stable, leo,          false, SWITCH_TO_CANARY",
            "true,  stable, leo,          true,  NONE",
            "true,  stable, someone-else, false, NONE",
            "true,  stable, someone-else, true,  NONE",

            // switch on, canary pod
            "true,  canary, leo,          true,  NONE",
            "true,  canary, leo,          false, NONE",
            "true,  canary, someone-else, true,  EVICT_TO_STABLE",
            "true,  canary, someone-else, false, EVICT_TO_STABLE",
    })
    void decisionTable(boolean enabled, String track, String username,
                       boolean hasCookie, CanaryAction expected) throws IOException {
        assertThat(decider(enabled, track).decide(username, hasCookie)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "roster lookup is case-insensitive: {0}")
    @CsvSource({"leo", "LEO", "Leo"})
    void rosterLookupIsCaseInsensitive(String username) throws IOException {
        assertThat(decider(true, "stable").decide(username, false))
                .isEqualTo(CanaryAction.SWITCH_TO_CANARY);
    }

    /**
     * Stable runs with the master switch ON, so the roster is the live switch,
     * and each pod reloads it on its own clock (kubelet sync <= 60s + reload
     * 30s). For up to ~90s after a user is taken off the roster, stable may
     * still list them while canary already does not. This walks that skew and
     * shows the bounce it can cause is bounded: at most two hops, once.
     *
     * There is deliberately no back-off cookie: the operating order (empty the
     * roster, wait >= 90s, only then turn the canary's master switch off) is
     * what keeps the skew window small, and the decision table needs no extra
     * state to terminate.
     */
    @Test
    void rosterRemovalConvergesWithinTwoHops() throws IOException {
        // Hop 1 — stable, roster not yet reloaded (still lists leo), user logs
        // in without a cookie: switched to canary.
        CanaryProperties stableProps = props(true, "stable");
        CanaryTrackDecider laggingStable = decider(stableProps, "leo");
        assertThat(laggingStable.decide("leo", false)).isEqualTo(CanaryAction.SWITCH_TO_CANARY);

        // Hop 2 — canary, roster already reloaded (leo removed), request carries
        // the cookie stable just issued: evicted back to stable, cookie cleared.
        CanaryTrackDecider reloadedCanary = decider(props(true, "canary"), "someone-else");
        assertThat(reloadedCanary.decide("leo", true)).isEqualTo(CanaryAction.EVICT_TO_STABLE);

        // Hop 3 does not happen. Back on stable the user still holds the session
        // from hop 1's login, so no login success handler fires and the decider
        // is never asked again — and the request-time eviction filter is inert
        // on the stable track, so it cannot re-switch them either. Even though
        // the lagging stable roster would still say SWITCH, nothing consults it:
        // the user stays on stable. (If they log in again AFTER stable reloads,
        // the reloaded roster says NONE.)
        CanaryEvictionFilter stableFilter = new CanaryEvictionFilter(
                laggingStable, new CanaryCookies(stableProps, "/gui_epmmFormQuery"), stableProps);
        assertThat(stableFilter.shouldNotFilter(
                new MockHttpServletRequest("GET", "/gui_epmmFormQuery/web/")))
                .as("the eviction filter must never run on stable")
                .isTrue();

        CanaryTrackDecider reloadedStable = decider(props(true, "stable"), "someone-else");
        assertThat(reloadedStable.decide("leo", false)).isEqualTo(CanaryAction.NONE);
    }

    private static CanaryProperties props(boolean enabled, String track) {
        CanaryProperties props = new CanaryProperties();
        props.setEnabled(enabled);
        props.setTrack(track);
        props.setCookiePath("/gui_epmmFormQuery");
        return props;
    }

    private CanaryTrackDecider decider(CanaryProperties props, String... rosterUsers) throws IOException {
        Path file = Files.createTempFile(tempDir, "pilot-users", ".txt");
        Files.writeString(file, String.join("\n", rosterUsers));
        props.setRosterFile(file);

        CanaryPilotRoster roster = new CanaryPilotRoster(props);
        roster.reload();
        return new CanaryTrackDecider(props, roster);
    }

    @ParameterizedTest(name = "unknown identity never switches: track={0}")
    @CsvSource({"stable", "canary"})
    void nullUsernameIsNeverSwitchedToCanary(String track) throws IOException {
        // On canary this returns EVICT, which is why CanaryEvictionFilter must
        // not call the decider for requests it cannot identify.
        CanaryAction action = decider(true, track).decide(null, false);
        assertThat(action).isNotEqualTo(CanaryAction.SWITCH_TO_CANARY);
    }
}
