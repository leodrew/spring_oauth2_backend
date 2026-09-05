package com.example.epmmformquery.canary;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The roster is the only thing standing between "a controlled pilot" and
 * "everyone on the canary", so its failure modes matter more than its happy
 * path. Everything unknown must resolve to "not a pilot user".
 */
class CanaryPilotRosterTest {

    @TempDir
    Path tempDir;

    private CanaryProperties propsFor(Path rosterFile) {
        CanaryProperties props = new CanaryProperties();
        props.setRosterFile(rosterFile);
        return props;
    }

    @Test
    void missingFileMeansNobodyIsAPilotUser() {
        Path absent = tempDir.resolve("does-not-exist.txt");
        CanaryPilotRoster roster = new CanaryPilotRoster(propsFor(absent));

        roster.reload();

        assertThat(roster.size()).isZero();
        assertThat(roster.contains("leo")).isFalse();
    }

    @Test
    void parsesNamesIgnoringCommentsAndBlankLines() throws Exception {
        Path file = tempDir.resolve("pilot-users.txt");
        Files.writeString(file, """
                # one preferred_username per line
                leo

                  alice
                # bob is on holiday
                """);

        CanaryPilotRoster roster = new CanaryPilotRoster(propsFor(file));
        roster.reload();

        assertThat(roster.size()).isEqualTo(2);
        assertThat(roster.contains("leo")).isTrue();
        assertThat(roster.contains("alice")).isTrue();
        assertThat(roster.contains("bob")).isFalse();
    }

    @Test
    void lookupIsCaseInsensitiveInBothDirections() throws Exception {
        Path file = tempDir.resolve("pilot-users.txt");
        Files.writeString(file, "LEO\n");

        CanaryPilotRoster roster = new CanaryPilotRoster(propsFor(file));
        roster.reload();

        assertThat(roster.contains("leo")).isTrue();
        assertThat(roster.contains("Leo")).isTrue();
        assertThat(roster.contains("LEO")).isTrue();
    }

    @Test
    void nullUsernameNeverMatches() throws Exception {
        Path file = tempDir.resolve("pilot-users.txt");
        Files.writeString(file, "leo\n");

        CanaryPilotRoster roster = new CanaryPilotRoster(propsFor(file));
        roster.reload();

        assertThat(roster.contains(null)).isFalse();
    }

    @Test
    void reloadPicksUpAnEditedFile() throws Exception {
        Path file = tempDir.resolve("pilot-users.txt");
        Files.writeString(file, "leo\n");

        CanaryPilotRoster roster = new CanaryPilotRoster(propsFor(file));
        roster.reload();
        assertThat(roster.contains("alice")).isFalse();

        // Content comparison, not mtime — a ConfigMap update swaps the ..data
        // symlink and mtime behaviour has varied across kubelet versions.
        Files.writeString(file, "leo\nalice\n");
        roster.reload();

        assertThat(roster.size()).isEqualTo(2);
        assertThat(roster.contains("alice")).isTrue();
    }

    @Test
    void aDisappearingFileClearsTheRoster() throws Exception {
        Path file = tempDir.resolve("pilot-users.txt");
        Files.writeString(file, "leo\n");

        CanaryPilotRoster roster = new CanaryPilotRoster(propsFor(file));
        roster.reload();
        assertThat(roster.contains("leo")).isTrue();

        Files.delete(file);
        roster.reload();

        assertThat(roster.size()).isZero();
        assertThat(roster.contains("leo")).isFalse();
    }

    @Test
    void anEmptyFileMeansNobody() throws Exception {
        Path file = tempDir.resolve("pilot-users.txt");
        Files.writeString(file, "# nobody yet\n");

        CanaryPilotRoster roster = new CanaryPilotRoster(propsFor(file));
        roster.reload();

        assertThat(roster.size()).isZero();
    }
}
