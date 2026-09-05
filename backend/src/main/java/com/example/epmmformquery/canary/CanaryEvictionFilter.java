package com.example.epmmformquery.canary;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Removes users from the canary track mid-session. Runs only on canary pods.
 *
 * It covers the two cases the login-time switch cannot: the master switch was
 * turned off (the canary is being wound down), and a user was taken off the
 * roster while still holding a valid cookie. It is also what makes the roster
 * an actual gate rather than a suggestion — CanaryCookies deliberately leaves
 * the cookie readable and writable by JavaScript, so anyone can put themselves
 * on the canary track; this filter is what puts them back.
 */
@Component
public class CanaryEvictionFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(CanaryEvictionFilter.class);

    /** Why a user was sent back to stable, as it appears in the log line. */
    private static final String CAUSE_MASTER_SWITCH_OFF = "master-switch-off";
    private static final String CAUSE_ROSTER_REMOVAL = "roster-removal";

    private final CanaryTrackDecider decider;
    private final CanaryCookies cookies;
    private final CanaryProperties props;

    public CanaryEvictionFilter(CanaryTrackDecider decider,
                                CanaryCookies cookies,
                                CanaryProperties props) {
        this.decider = decider;
        this.cookies = cookies;
        this.props = props;
    }

    /** Completely inert on stable, which is 100% of production traffic. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !props.isCanaryTrack();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Eviction eviction = null;
        try {
            eviction = evictionFor(request);
        } catch (Exception e) {
            log.warn("canary eviction check failed, passing request through", e);
        }

        if (eviction == null) {
            // Deliberately silent. This filter is on the path of EVERY request
            // the canary pod serves, so a line here would bury the eviction
            // lines it exists to make findable.
            chain.doFilter(request, response);
            return;
        }

        response.addHeader(HttpHeaders.SET_COOKIE, cookies.clear());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");

        // Same shape as the login-time log in CanarySwitch, on purpose: an
        // on-call engineer greps 'canary EVICT_TO_STABLE' once and sees both
        // exits. An eviction is indistinguishable from a fault from the user's
        // side — they simply end up back on stable — so without this line the
        // deliberate case and the broken case look identical in the logs. The
        // cause matters too: a wind-down evicts everyone at once, and that
        // burst must not read as the roster file having been emptied.
        log.info("canary {}: redirecting to {} (user={}, cause={})",
                CanaryAction.EVICT_TO_STABLE, props.getEntryPath(),
                eviction.username(), eviction.cause());

        response.sendRedirect(props.getEntryPath());
    }

    /**
     * An eviction that is going to happen, carrying what the log line needs.
     *
     * A bare boolean would do for the routing decision, but then the username
     * would have to be resolved a second time at log time — and a log line
     * that recomputes what it reports can drift from the decision it claims to
     * describe.
     */
    private record Eviction(String username, String cause) {
    }

    /** @return the eviction to perform, or null to pass the request through. */
    private Eviction evictionFor(HttpServletRequest request) {
        if (!isNavigation(request) || !cookies.present(request)) {
            return null;
        }

        // The self-service escape hatch clears the cookie itself. Left to this
        // filter, a pilot user still on the roster would be passed through and
        // reach the controller while a removed user would be evicted here
        // instead — the same end state, arrived at by coincidence, and only
        // one of the two paths logs cause=self-service. Explicit pass-through
        // makes the endpoint's own redirect the one that always takes effect.
        if (props.getLeavePath().equals(request.getRequestURI())) {
            return null;
        }

        // *** LOAD-BEARING GUARD — DO NOT REMOVE ***
        //
        // Sessions in this app are in-memory per pod (see CLAUDE.md, "Critical
        // constraints"). A user who has just been switched over on stable
        // arrives here carrying a JSESSIONID this pod has never seen, so their
        // FIRST canary request is always unauthenticated. At this point in the
        // chain AnonymousAuthenticationFilter has not run either, so the
        // authentication is null rather than anonymous.
        //
        // Without this guard the username resolves to null, the roster lookup
        // misses, and the decider evicts them — sending every pilot user
        // straight back to stable, where their old session is still valid and
        // no login success handler fires to re-issue the cookie. The net effect
        // is that nobody can ever reach the canary, silently.
        //
        // Passing unauthenticated requests through lets the OAuth2 flow run
        // (silently, via prompt=none) and the decision is made on the next
        // request, when there is an identity to decide about.
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            return null;
        }

        String username = CanaryUsernames.of(auth);
        if (decider.decide(username, true) != CanaryAction.EVICT_TO_STABLE) {
            return null;
        }

        // The decider evicts on the canary track for exactly two reasons (see
        // its state table), and the master switch is checked first, so a
        // disabled canary is always the switch and never the roster.
        return new Eviction(username,
                props.isEnabled() ? CAUSE_ROSTER_REMOVAL : CAUSE_MASTER_SWITCH_OFF);
    }

    /**
     * Only real browser navigations get a 302.
     *
     * Redirecting a POST drops the request body; redirecting an XHR hands the
     * SPA an HTML page where it expected JSON, which surfaces as an error
     * nobody can trace back to here.
     */
    private boolean isNavigation(HttpServletRequest request) {
        if (!"GET".equals(request.getMethod())) {
            return false;
        }
        if ("XMLHttpRequest".equals(request.getHeader("X-Requested-With"))) {
            return false;
        }

        String dest = request.getHeader("Sec-Fetch-Dest");
        if (dest != null) {
            return "document".equals(dest);          // most precise, modern browsers
        }

        String accept = request.getHeader(HttpHeaders.ACCEPT);   // fallback
        return accept != null && accept.contains(MediaType.TEXT_HTML_VALUE);
    }
}
