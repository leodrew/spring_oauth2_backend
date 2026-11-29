package com.example.epmmformquery.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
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

    @Test
    void thePostInjectionCheckComparesContentAtTheReadPath() throws IOException {
        // The grep above only proves an index.html EXISTS at the read path, and
        // a placeholder index.html is committed at exactly that path — so the
        // grep passes on a broken injection. The byte-for-byte cmp against the
        // frontend build output is the only form of the check that can fail;
        // deleting it must fail this test, not just the next deploy.
        String dockerfile = Files.readString(dockerfilePath(), StandardCharsets.UTF_8);
        assertThat(dockerfile)
                .as("the read path the cmp checks is built from APP_CLASSPATH_BASE")
                .contains("READS=\"${BASE}/${APP_CLASSPATH_BASE}/index.html\"")
                .as("the injected file is compared byte-for-byte with the build output")
                .contains("cmp -s /tmp/spa/index.html \"${READS}\"")
                .as("a mismatch fails the build")
                .containsPattern("cmp -s /tmp/spa/index\\.html \"\\$\\{READS}\"\\s*\\\\?\\s*\\|\\|[\\s\\S]{0,400}?exit 1");
    }

    // ---- Stage 3 (runtime) must match the track-a Deployments ----------------
    //
    // The image's defaults are what a `docker run` comparison, a local repro or
    // a future manifest that forgets a field inherits. Each one below used to
    // disagree with the Deployments in a way that only shows up off-cluster.

    @Test
    void theRuntimeStageDoesNotBakeInASpringConfigLocation() throws IOException {
        // The image used to set SPRING_CONFIG_LOCATION=file:/config/application.yaml
        // while the Deployments point it at a different path. Replace semantics
        // mean an image run without the Deployment's env then looks for a file
        // that is never mounted. The Deployment owns this variable alone.
        assertThat(runtimeStage())
                .as("stage 3 must not set SPRING_CONFIG_LOCATION; the Deployment supplies it")
                .noneMatch(line -> line.matches("^ENV +SPRING_CONFIG_LOCATION\\b.*"));
    }

    @Test
    void theRuntimeUserIsTheUidTheDeploymentsRunAs() throws IOException {
        // runAsUser/fsGroup are 1000 in both track-a Deployments. An image USER
        // that differs means `docker run` exercises a different UID (and so
        // different file permissions) from the pod.
        String lastUser = null;
        for (String line : runtimeStage()) {
            if (line.startsWith("USER ")) {
                lastUser = line.substring("USER ".length()).trim();
            }
        }
        assertThat(lastUser)
                .as("the last USER in stage 3 must match runAsUser/fsGroup 1000")
                .isIn("1000", "1000:1000");
    }

    @Test
    void theRuntimeStageExposesExactlyTheAppAndManagementPorts() throws IOException {
        List<String> exposed = new ArrayList<>();
        for (String line : runtimeStage()) {
            if (line.startsWith("EXPOSE ")) {
                exposed.addAll(Arrays.asList(
                        line.substring("EXPOSE ".length()).trim().split(" +")));
            }
        }
        assertThat(exposed)
                .as("8080 = application, 8081 = management (Prometheus); nothing else listens")
                .containsExactlyInAnyOrder("8080", "8081");
    }

    /** Trimmed, non-comment lines after the last FROM, i.e. the runtime stage. */
    private List<String> runtimeStage() throws IOException {
        List<String> stage = new ArrayList<>();
        for (String raw : Files.readAllLines(dockerfilePath(), StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.startsWith("FROM ")) {
                stage.clear();
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                stage.add(line);
            }
        }
        assertThat(stage).as("Dockerfile has a runtime stage").isNotEmpty();
        return stage;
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
