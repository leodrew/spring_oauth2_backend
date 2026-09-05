package com.example.epmmformquery.canary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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

    @ParameterizedTest(name = "unknown identity never switches: track={0}")
    @CsvSource({"stable", "canary"})
    void nullUsernameIsNeverSwitchedToCanary(String track) throws IOException {
        // On canary this returns EVICT, which is why CanaryEvictionFilter must
        // not call the decider for requests it cannot identify.
        CanaryAction action = decider(true, track).decide(null, false);
        assertThat(action).isNotEqualTo(CanaryAction.SWITCH_TO_CANARY);
    }
}
