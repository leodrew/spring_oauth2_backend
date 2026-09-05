package com.example.epmmformquery.canary;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * The login-time half of canary routing, kept out of LoginSuccessHandler so
 * that all canary code lives in one package and can later be lifted into a
 * shared starter as a unit.
 *
 * WHY THIS HANGS OFF THE EXISTING HANDLER RATHER THAN REPLACING IT: the
 * obvious wiring — oauth2Login(o -> o.successHandler(canaryHandler)) — would
 * displace LoginSuccessHandler, whose sole job is issuing the ea_login_hint
 * cookie. Without that cookie SilentAuthRequestResolver never adds
 * prompt=none, and every expired session starts showing users a Keycloak login
 * form again. There is no error when that happens; it just quietly stops being
 * silent. One handler, one path, and the hint cookie is set before this class
 * is ever consulted.
 */
@Component
public class CanarySwitch {

    private static final Logger log = LoggerFactory.getLogger(CanarySwitch.class);

    private final CanaryTrackDecider decider;
    private final CanaryCookies cookies;
    private final CanaryProperties props;

    public CanarySwitch(CanaryTrackDecider decider, CanaryCookies cookies, CanaryProperties props) {
        this.decider = decider;
        this.cookies = cookies;
        this.props = props;
    }

    /**
     * Applies the routing decision for a just-authenticated user.
     *
     * @return true when this method has fully written the response (cookie set
     *         and redirect issued) and the caller must NOT continue with its
     *         normal success flow; false to proceed as usual.
     */
    public boolean applyOnLoginSuccess(HttpServletRequest request,
                                       HttpServletResponse response,
                                       Authentication authentication) throws IOException {

        CanaryAction action;
        try {
            action = decider.decide(CanaryUsernames.of(authentication), cookies.present(request));
        } catch (Exception e) {
            // This runs on 100% of production logins. Canary routing is a
            // convenience; being able to log in is not. Any failure here means
            // "leave the user where they are", never "block the login".
            log.warn("canary decision failed, staying on current track", e);
            return false;
        }

        if (action == CanaryAction.NONE) {
            return false;
        }

        response.addHeader(HttpHeaders.SET_COOKIE,
                action == CanaryAction.SWITCH_TO_CANARY ? cookies.issue() : cookies.clear());

        // A cached 302 would pin the browser to a stale routing decision.
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");

        log.info("canary {}: redirecting to {}", action, props.getEntryPath());

        // Deliberately NOT the saved request: that URL was resolved against the
        // other track's frontend build, and a route the new bundle renamed
        // would 404. One extra hop buys a guaranteed valid landing page.
        response.sendRedirect(props.getEntryPath());
        return true;
    }
}
