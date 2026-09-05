package com.example.epmmformquery.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

/**
 * Says loudly, at startup, whether the SPA bundle is actually in the image.
 *
 * WHY THIS EXISTS: the bundle is not built by Maven. It is injected into the
 * already-built jar at image build time ("jar surgery"), so the failure mode is
 * an injection destination that does not match app.frontend.classpath-base —
 * and that failure is invisible everywhere anyone looks. The jar builds, the
 * container starts, /actuator/health is UP, every /rs/** call answers normally,
 * and only the pages 404. Coming out of the SPA fallback in {@link WebAppConfig}
 * that 404 is indistinguishable from an ordinary missing route, so nothing in
 * the platform reports it and the first notification is a user saying the site
 * is blank.
 *
 * IT LOGS AND CONTINUES, ON PURPOSE. Failing startup would convert a broken
 * frontend into a CrashLoopBackOff that also takes the working API down with
 * it, and on the canary track it would strand cookie holders on a 503 — the
 * same reason a canary is wound down with the master switch and never with
 * replicas: 0. One ERROR line naming the two properties that have to agree is
 * enough to fix it in a single step.
 *
 * The lookup deliberately mirrors {@link WebAppConfig}'s resolver:
 * resource-location first, then the classpath-base fallback. A check that
 * disagreed with the handler it describes would either cry wolf on a working
 * app or stay quiet on a broken one.
 */
@Component
public class FrontendBundleCheck {

    private static final Logger log = LoggerFactory.getLogger(FrontendBundleCheck.class);

    private static final String INDEX = "index.html";

    private final ResourceLoader resourceLoader;
    private final String resourceLocation;
    private final String classpathBase;

    public FrontendBundleCheck(
            ResourceLoader resourceLoader,
            @Value("${app.frontend.resource-location:classpath:/gui_epmmFormQuery/web/}") String resourceLocation,
            @Value("${app.frontend.classpath-base:gui_epmmFormQuery/web}") String classpathBase) {
        this.resourceLoader = resourceLoader;
        this.resourceLocation = resourceLocation;
        this.classpathBase = classpathBase;
    }

    /**
     * Runs once the context is up. ApplicationReadyEvent rather than a
     * post-construct hook, so the line lands after the startup banner, where an
     * operator reading a pod's first screen of logs will actually see it.
     */
    @EventListener(ApplicationReadyEvent.class)
    void checkOnStartup() {
        Resource index = resolveIndex();
        if (index == null) {
            log.error("frontend bundle MISSING: {} did not resolve under "
                            + "app.frontend.resource-location={} nor on the classpath at {}/{}. "
                            + "Every SPA page will 404 while the API and the health endpoint stay "
                            + "green, so nothing else will report this. The bundle is injected into "
                            + "the jar at image build time — check that the injection destination "
                            + "equals app.frontend.classpath-base.",
                    INDEX, resourceLocation, classpathBase, INDEX);
            return;
        }
        log.info("frontend bundle present: {} resolved at {}", INDEX, index.getDescription());
    }

    /**
     * The resolved index.html, or null when neither lookup finds one.
     *
     * Note that resource-location must carry its trailing slash: createRelative
     * resolves against the last path segment, exactly as addResourceLocations
     * does, so a missing slash misresolves here in the same way it misresolves
     * there. That is the intent — this check should be wrong wherever the
     * handler is wrong, and only there.
     */
    private Resource resolveIndex() {
        Resource fromLocation = readable(() -> resourceLoader.getResource(resourceLocation).createRelative(INDEX));
        if (fromLocation != null) return fromLocation;
        return readable(() -> new ClassPathResource(classpathBase + "/" + INDEX));
    }

    /** A resource that exists and can be opened, or null — never an exception. */
    private Resource readable(ResourceSupplier supplier) {
        try {
            Resource r = supplier.get();
            return (r.exists() && r.isReadable()) ? r : null;
        } catch (Exception ex) {
            // A malformed location must produce the same ERROR as an absent
            // file, not an exception on a startup path that has to stay boring.
            log.debug("frontend bundle probe failed", ex);
            return null;
        }
    }

    @FunctionalInterface
    private interface ResourceSupplier {
        Resource get() throws Exception;
    }
}
