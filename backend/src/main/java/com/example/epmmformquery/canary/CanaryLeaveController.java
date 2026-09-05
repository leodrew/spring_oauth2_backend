package com.example.epmmformquery.canary;

import java.net.URI;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The self-service way off the canary track.
 *
 * WHY THIS EXISTS. Every other exit needs something else to still be working:
 * CanarySwitch needs the user to log in again, CanaryEvictionFilter needs the
 * roster to be edited or the master switch flipped, and the bookmarklet in the
 * pilot guide needs the user to run JavaScript. A canary frontend that fails
 * to boot leaves a pilot user on a blank page with none of those within reach,
 * still holding a cookie that pins every reload to the same broken pod. This
 * endpoint is a plain server-side redirect: no JavaScript, no login, no
 * operator in the loop.
 *
 * THREE THINGS ARE LOAD-BEARING HERE.
 *
 * 1. It must stay permitAll (SecurityConfig). The failure it rescues you from
 *    frequently comes WITH a dead session, and a redirect to Keycloak is not
 *    an escape hatch. There is nothing to protect: the endpoint reads no state
 *    and its only effect is to expire a routing flag.
 *
 * 2. CanaryEvictionFilter must pass this path through. That filter would
 *    otherwise answer some callers with its own 302 first, and which of the
 *    two redirects a user gets would depend on whether they happen to be on
 *    the roster — the same outcome by coincidence rather than by design.
 *
 * 3. The cookie must be expired via CanaryCookies.clear(). A Set-Cookie only
 *    replaces an existing cookie when the name, Path and Domain all match; get
 *    one wrong and the browser keeps the original and quietly stays on canary.
 *
 * The full path is written out via the configured property because this app
 * deliberately sets no server.servlet.context-path (see CLAUDE.md), and it
 * lives at /canary/leave rather than under /page/ because
 * ExternalPageController's /{pageName:[a-z0-9-]{1,40}} mapping would swallow
 * the name — and that controller is Fortify-hardened, so request data must
 * never reach it.
 */
@RestController
public class CanaryLeaveController {

    private static final Logger log = LoggerFactory.getLogger(CanaryLeaveController.class);

    /** Third value of the shared {@code cause=} field, alongside the filter's two. */
    private static final String CAUSE_SELF_SERVICE = "self-service";

    private final CanaryCookies cookies;
    private final CanaryProperties props;

    public CanaryLeaveController(CanaryCookies cookies, CanaryProperties props) {
        this.cookies = cookies;
        this.props = props;
    }

    @GetMapping("${app.canary.leave-path:/gui_epmmFormQuery/canary/leave}")
    public ResponseEntity<Void> leave(Authentication authentication) {
        // Same prefix as CanarySwitch and CanaryEvictionFilter, because it is
        // the same event: one grep 'canary EVICT_TO_STABLE' has to find every
        // way a user leaves the track. This one is the cause an on-call
        // engineer most wants named — self-service means the user acted, so
        // whatever they were seeing is worth asking them about.
        //
        // user= is often "anonymousUser" here and that is not a defect: this
        // path is permitAll precisely so a user with a dead session can still
        // use it (see CanaryUsernames, which resolves null/anonymous rather
        // than throwing).
        log.info("canary {}: redirecting to {} (user={}, cause={})",
                CanaryAction.EVICT_TO_STABLE, props.getEntryPath(),
                CanaryUsernames.of(authentication), CAUSE_SELF_SERVICE);

        // Idempotent on purpose: no check for the cookie being present. Users
        // bookmark this, hit it twice, or hit it from stable, and every one of
        // those has to be an uneventful redirect rather than an error page.

        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.SET_COOKIE, cookies.clear())
                // A cached 302 would pin the browser to a routing decision it
                // has already reversed, and the escape hatch would work once.
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .location(URI.create(props.getEntryPath()))
                .build();
    }
}
