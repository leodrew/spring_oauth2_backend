package com.example.epmmformquery.canary;

import java.nio.file.Path;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for automatic canary track routing.
 *
 * The mechanism: the VirtualService routes any request carrying
 * "canary=always" to the canary subset. Historically pilot users pasted that
 * cookie in by hand; these components issue it from the server instead, driven
 * by a roster file mounted from a mutable ConfigMap.
 *
 * SAFETY POSTURE: every default here is the one that keeps traffic on stable.
 * {@link #enabled} defaults to false so a pod that never received the canary
 * config cannot start handing out routing cookies, and an unreadable roster
 * resolves to the empty set rather than "everybody".
 */
@ConfigurationProperties(prefix = "app.canary")
public class CanaryProperties {

    /**
     * Master switch. Deployed, BOTH tracks run with APP_CANARY_ENABLED=true and
     * the pilot roster is the live switch: stable switches whoever is on it at
     * login, canary evicts whoever is not. Starting or ending a pilot is a
     * roster edit, never a restart of stable.
     *
     * The jar default is still FALSE on purpose, so a bare {@code java -jar} or
     * a pod that never received the canary config routes nobody.
     *
     * Because stable is always on, the roster must be emptied BEFORE the canary
     * goes away. Wind-down order: empty the roster, wait >= 90s (kubelet sync
     * <= 60s + roster reload 30s), set the canary's APP_CANARY_ENABLED=false
     * (drains remaining cookie holders on their next navigation), then roll the
     * canary image back. Never scale the canary to replicas 0: a non-empty
     * roster with no canary endpoint strands switched users on a 503 (the
     * VirtualService rule still matches the cookie, the subset has no endpoint).
     */
    private boolean enabled = false;

    /**
     * Which track this pod is. Injected from the APP_TRACK env var, which both
     * Deployments already set. Everything in the decision table keys off this.
     */
    private String track = "stable";

    /** Must match the regex in the VirtualService's pilot-run rule. */
    private String cookieName = "canary";

    /** Must match the regex in the VirtualService's pilot-run rule. */
    private String cookieValue = "always";

    /**
     * Kept in step with the manual bookmarklet the pilot guide used to hand
     * out. It bounds how long a stale cookie can survive if every server-side
     * eviction path somehow fails.
     */
    private Duration cookieMaxAge = Duration.ofHours(8);

    /**
     * Cookie Path. Scoped to the app's context prefix, NOT "/".
     *
     * This deliberately departs from the design document, which suggested "/"
     * so that /actuator would switch tracks too. This app does not need that:
     * kubelet probes reach the pod directly, never through Envoy. Meanwhile
     * SecurityConfig already scopes XSRF-TOKEN to the context prefix so a
     * sibling app on the same gateway host cannot clobber it (review F8) —
     * a host-wide routing cookie would break that same rule.
     *
     * Consequence to be aware of: the VirtualService pilot-run rule has no uri
     * match, so requests outside the prefix simply stop carrying the cookie and
     * fall through to the stable route. That is the intended behaviour.
     *
     * WHY UNSET MEANS THE CONTEXT PREFIX, not "/": application.yml sets
     * this from ${app.context-prefix}, but deployed pods do not read that file —
     * the ConfigMap REPLACES it (SPRING_CONFIG_LOCATION). A ConfigMap that drops
     * the cookie-path key falls back to this field. With "/" here, that edit
     * produced a host-wide cookie that nothing could remove:
     * {@link CanaryCookies#clear} expires the cookie with this same property, and
     * a Set-Cookie only replaces a cookie whose name, Path and Domain ALL match.
     * Any cookie issued under a different Path (e.g. "/" from one pod or
     * version, prefix from another) survives every eviction and leave request,
     * and the VirtualService keeps routing the user to canary for the full
     * cookie max-age (8h). Unset (null), {@link CanaryCookies} uses the
     * app.context-prefix the pod actually runs under — the same Path the yml
     * would have given — so issue and clear always agree, and there is no
     * second copy of the prefix to go stale (CanaryCookiePathTest).
     */
    private String cookiePath;

    /**
     * Roster file. The ConfigMap is mounted as a DIRECTORY, never with subPath:
     * kubelet swaps the ..data symlink atomically on update, and a subPath
     * mount is bound to the original inode and would never see a change.
     */
    private Path rosterFile = Path.of("/app/canary/pilot-users.txt");

    /**
     * Where to send the browser after a track switch.
     *
     * Cross-track redirects deliberately ignore the saved request: that URL was
     * resolved against the OTHER track's build, and a route the new frontend
     * renamed would land the user on a 404. One extra hop buys a guaranteed
     * valid landing page.
     */
    private String entryPath = "/gui_epmmFormQuery/web/";

    /**
     * The self-service escape hatch: GET this and you are put back on stable.
     *
     * ONE property, read in THREE places that must agree — the controller's
     * @GetMapping, the permitAll entry in SecurityConfig, and the pass-through
     * in CanaryEvictionFilter. Every disagreement between them fails silently:
     * a mapping the permitAll list does not cover answers a logged-out user
     * with a redirect to Keycloak, and a path the eviction filter does not skip
     * gets the filter's own 302 instead of the controller's, so the cookie is
     * cleared by whichever of the two happens to run — behaviour by accident.
     *
     * Deliberately NOT under /page/: ExternalPageController maps
     * /{pageName:[a-z0-9-]{1,40}} and would swallow the name, and that
     * controller is Fortify-hardened — request data must never reach it.
     */
    private String leavePath = "/gui_epmmFormQuery/canary/leave";

    /** True when this pod is running the canary track. */
    public boolean isCanaryTrack() {
        return "canary".equalsIgnoreCase(track);
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String getTrack() { return track; }
    public void setTrack(String track) { this.track = track; }

    public String getCookieName() { return cookieName; }
    public void setCookieName(String cookieName) { this.cookieName = cookieName; }

    public String getCookieValue() { return cookieValue; }
    public void setCookieValue(String cookieValue) { this.cookieValue = cookieValue; }

    public Duration getCookieMaxAge() { return cookieMaxAge; }
    public void setCookieMaxAge(Duration cookieMaxAge) { this.cookieMaxAge = cookieMaxAge; }

    public String getCookiePath() { return cookiePath; }
    public void setCookiePath(String cookiePath) { this.cookiePath = cookiePath; }

    public Path getRosterFile() { return rosterFile; }
    public void setRosterFile(Path rosterFile) { this.rosterFile = rosterFile; }

    public String getEntryPath() { return entryPath; }
    public void setEntryPath(String entryPath) { this.entryPath = entryPath; }

    public String getLeavePath() { return leavePath; }
    public void setLeavePath(String leavePath) { this.leavePath = leavePath; }
}
