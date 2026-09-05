package com.example.epmmformquery.config;

import java.time.Duration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Guards the startup check for the SPA bundle.
 *
 * THE FAILURE THIS EXISTS FOR: the bundle is not produced by Maven — it is
 * injected into the jar at image build time, so the thing that goes wrong is
 * an injection path that does not match app.frontend.classpath-base. That
 * failure is silent in every place anyone looks: the jar builds, the container
 * starts, /actuator/health is UP, /rs/** answers normally, and only the pages
 * 404 — which, coming out of the SPA fallback, is indistinguishable from an
 * ordinary missing route. Without this check the first report comes from a user.
 *
 * Two halves are asserted, and both matter. The check must SAY something when
 * the bundle is missing, and it must NOT take the application down — a broken
 * frontend that CrashLoopBackOffs also kills the working API, and on the canary
 * track it strands cookie holders on a 503.
 */
@SpringBootTest
@AutoConfigureMockMvc   // matches the other @SpringBootTest classes so the cached context is reused
@ActiveProfiles("test")
class FrontendBundlePresenceTest {

    /** The real values from application.yml. */
    private static final String REAL_LOCATION = "classpath:/gui_epmmFormQuery/web/";
    private static final String REAL_BASE = "gui_epmmFormQuery/web";

    /** Nothing is published under these — the "bad image" case. */
    private static final String EMPTY_LOCATION = "classpath:/no-such-bundle-location/";
    private static final String EMPTY_BASE = "no-such-bundle-base";

    @Autowired ApplicationContext applicationContext;

    private ch.qos.logback.classic.Logger checkLogger;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void captureCheckLogs() {
        checkLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(FrontendBundleCheck.class);
        // Pinned, not inherited: surefire runs one JVM and an earlier
        // @SpringBootTest has already reconfigured logback.
        checkLogger.setLevel(Level.INFO);
        logs = new ListAppender<>();
        logs.start();
        checkLogger.addAppender(logs);
    }

    @AfterEach
    void releaseCheckLogs() {
        checkLogger.detachAppender(logs);
        checkLogger.setLevel(null);
        logs.stop();
    }

    // ---------------------------------------------------------------- setup

    private FrontendBundleCheck check(String resourceLocation, String classpathBase) {
        return new FrontendBundleCheck(new DefaultResourceLoader(), resourceLocation, classpathBase);
    }

    private java.util.List<ILoggingEvent> at(Level level) {
        return logs.list.stream().filter(e -> e.getLevel() == level).toList();
    }

    // ------------------------------------------------------- missing bundle

    @Test
    void aMissingBundleLogsOneErrorNamingBothConfiguredPaths() {
        check(EMPTY_LOCATION, EMPTY_BASE).checkOnStartup();

        assertThat(at(Level.ERROR))
                .as("a missing bundle must log exactly one ERROR")
                .hasSize(1);
        // Both values, because the fix is always making these two agree with
        // where the image actually put the files.
        assertThat(at(Level.ERROR).get(0).getFormattedMessage())
                .contains(EMPTY_LOCATION)
                .contains(EMPTY_BASE);
    }

    @Test
    void aMissingBundleDoesNotFailStartup() {
        // Logs and continues, on purpose: the API and the health endpoint are
        // still fine, and a hard failure would take them down too.
        assertThatCode(() -> check(EMPTY_LOCATION, EMPTY_BASE).checkOnStartup())
                .doesNotThrowAnyException();
    }

    // ------------------------------------------------------- present bundle

    @Test
    void aPresentBundleLogsNoErrorAndConfirmsAtInfo() {
        check(REAL_LOCATION, REAL_BASE).checkOnStartup();

        assertThat(at(Level.ERROR)).as("the bundle is present, so nothing is wrong").isEmpty();
        assertThat(at(Level.INFO))
                .as("silence would leave nobody able to tell the check ran")
                .hasSize(1);
    }

    @Test
    void theClasspathBaseFallbackCountsAsPresent() {
        // WebAppConfig's resolver tries resource-location first and then
        // classpath-base, so the check has to consider a resource reachable
        // by EITHER route present — otherwise it cries wolf on a working app.
        check(EMPTY_LOCATION, REAL_BASE).checkOnStartup();

        assertThat(at(Level.ERROR)).isEmpty();
    }

    // -------------------------------------------------------------- wiring

    @Test
    void theCheckRunsOnApplicationStartup() {
        // Registration and the startup hook together: a check nobody invokes
        // passes every unit test above and still never runs in production.
        ConfigurableApplicationContext ctx = (ConfigurableApplicationContext) applicationContext;
        assertThat(ctx.getBeanNamesForType(FrontendBundleCheck.class)).hasSize(1);

        ctx.publishEvent(new ApplicationReadyEvent(
                new SpringApplication(), new String[0], ctx, Duration.ZERO));

        assertThat(at(Level.INFO))
                .as("the bean must react to ApplicationReadyEvent")
                .hasSize(1);
        assertThat(at(Level.INFO).get(0).getFormattedMessage()).contains("index.html");
    }
}
