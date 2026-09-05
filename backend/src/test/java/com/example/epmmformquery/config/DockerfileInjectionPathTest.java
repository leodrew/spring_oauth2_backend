package com.example.epmmformquery.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the repo-root Dockerfile's SPA injection destination to the property the
 * application actually reads.
 *
 * WHY A TEST AND NOT JUST A COMMENT: this is one setting written in two files —
 * {@code ARG PROJECT_NAME}/{@code ARG STATIC_DIR} in the Dockerfile and
 * {@code app.frontend.classpath-base} in application.yml — and nothing at
 * runtime makes them agree. The §14 source of the Dockerfile carried
 * {@code STATIC_DIR=dist} against a classpath-base of {@code web}, which puts
 * the whole bundle at a path nobody serves. That failure is invisible in every
 * place anyone looks: the jar builds, the image builds, the container starts,
 * /actuator/health is UP, /rs/** answers, and only the pages 404 — and coming
 * out of {@link WebAppConfig}'s SPA fallback that 404 is indistinguishable from
 * an ordinary missing route. {@link FrontendBundleCheck} shouts about it at
 * startup; this test stops it reaching an image at all.
 *
 * The classpath-base side is read from the Spring {@code Environment} rather
 * than by parsing application.yml, so the comparison is against the value the
 * application resolves — a placeholder or a profile override cannot make the
 * two look equal here while differing at runtime.
 *
 * Annotations mirror {@link SpaFallbackTest} so this class shares that cached
 * application context instead of paying for a second refresh; it never touches
 * MockMvc itself.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DockerfileInjectionPathTest {

    /** ARG NAME=value, ignoring inline continuations and comment lines. */
    private static final Pattern ARG = Pattern.compile("^ARG +([A-Z_][A-Z0-9_]*)=([^ ]+) *$");

    @Value("${app.frontend.classpath-base}")
    private String classpathBase;

    @Test
    void theInjectionDestinationEqualsTheClasspathTheApplicationReads() throws IOException {
        Map<String, String> args = dockerfileArgs();

        assertThat(args).containsKeys("PROJECT_NAME", "STATIC_DIR");
        assertThat(args.get("PROJECT_NAME") + "/" + args.get("STATIC_DIR"))
                .as("Dockerfile injects into PROJECT_NAME/STATIC_DIR; the application only ever "
                        + "reads app.frontend.classpath-base. Different values = a 404 SPA.")
                .isEqualTo(this.classpathBase);
    }

    @Test
    void theVerificationStepChecksTheApplicationsOwnReadPath() throws IOException {
        // The original verification grepped the ${PROJECT_NAME}/${STATIC_DIR}
        // it had just injected into, i.e. it asked whether cp had worked. That
        // passes just as happily when the destination is wrong, which is the
        // only case worth catching. The check now names the read path itself.
        Map<String, String> args = dockerfileArgs();

        assertThat(args)
                .as("APP_CLASSPATH_BASE carries the application's read path into the build")
                .containsKey("APP_CLASSPATH_BASE");
        assertThat(args.get("APP_CLASSPATH_BASE")).isEqualTo(this.classpathBase);

        String dockerfile = Files.readString(dockerfilePath(), StandardCharsets.UTF_8);
        assertThat(dockerfile)
                .as("the post-injection grep must be expressed in the read path, not in the "
                        + "destination variables it is supposed to be checking")
                .contains("grep \"${APP_CLASSPATH_BASE}/index.html\"")
                .doesNotContain("grep \"${PROJECT_NAME}/${STATIC_DIR}/index.html\"");
    }

    private Map<String, String> dockerfileArgs() throws IOException {
        Map<String, String> args = new HashMap<>();
        for (String line : Files.readAllLines(dockerfilePath(), StandardCharsets.UTF_8)) {
            Matcher m = ARG.matcher(line);
            if (m.matches()) {
                args.put(m.group(1), m.group(2));
            }
        }
        return args;
    }

    /**
     * Surefire runs with the Maven module (backend/) as the working directory
     * and the Dockerfile lives one level up at the repo root, because its build
     * context has to span backend/ and frontend/. Absence is a failure, not a
     * skip: an unextracted Dockerfile is the state this story removed.
     */
    private Path dockerfilePath() {
        Path here = Path.of("Dockerfile");
        Path repoRoot = Path.of("..", "Dockerfile");
        assertThat(Files.exists(here) || Files.exists(repoRoot))
                .as("Dockerfile must exist at the repo root (looked in %s and %s)",
                        here.toAbsolutePath(), repoRoot.toAbsolutePath())
                .isTrue();
        return Files.exists(repoRoot) ? repoRoot : here;
    }
}
