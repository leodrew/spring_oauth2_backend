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
        boolean evict = false;
        try {
            evict = shouldEvict(request);
        } catch (Exception e) {
            log.warn("canary eviction check failed, passing request through", e);
        }

        if (!evict) {
            chain.doFilter(request, response);
            return;
        }

        response.addHeader(HttpHeaders.SET_COOKIE, cookies.clear());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.sendRedirect(props.getEntryPath());
    }

    private boolean shouldEvict(HttpServletRequest request) {
        if (!isNavigation(request) || !cookies.present(request)) {
            return false;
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
            return false;
        }

        return decider.decide(CanaryUsernames.of(auth), true) == CanaryAction.EVICT_TO_STABLE;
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
