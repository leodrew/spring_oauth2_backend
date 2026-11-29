package com.example.epmmformquery.canary;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import com.example.epmmformquery.config.ContextPrefix;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

/** Builds and reads the routing cookie the VirtualService matches on. */
@Component
public class CanaryCookies {

    private final CanaryProperties props;

    /** app.canary.cookie-path when set, otherwise the context prefix (default /gui_epmmFormQuery); "/" only when the prefix is empty (root deployment). */
    private final String path;

    public CanaryCookies(CanaryProperties props,
                         @Value("${app.context-prefix:/gui_epmmFormQuery}") String contextPrefix) {
        this.props = props;
        String configured = props.getCookiePath();
        this.path = (configured == null || configured.isBlank()) ? ContextPrefix.cookiePath(contextPrefix) : configured;
    }

    /** Set-Cookie value that routes this browser to canary. */
    public String issue() {
        return base(props.getCookieValue())
                .maxAge(props.getCookieMaxAge())
                .build()
                .toString();
    }

    /** Set-Cookie value that expires the routing cookie, returning to stable. */
    public String clear() {
        return base("")
                .maxAge(Duration.ZERO)
                .build()
                .toString();
    }

    private ResponseCookie.ResponseCookieBuilder base(String value) {
        return ResponseCookie.from(props.getCookieName(), value)
                // Scoped to the context prefix rather than host-wide — see
                // CanaryProperties.cookiePath for why this departs from the
                // design document.
                .path(path)
                .secure(true)
                // NOT HttpOnly, deliberately: the manual bookmarklet in the
                // pilot guide stays available as a fallback when automatic
                // switching misbehaves. The cookie holds no secret — it is a
                // routing flag.
                //
                // The consequence is that the roster alone is not an access
                // control; anyone can set this cookie by hand. What actually
                // enforces the roster is CanaryEvictionFilter, which removes
                // non-pilot users once they authenticate on the canary pod.
                // Do not delete that filter as a simplification without
                // understanding that it is also the gate.
                .httpOnly(false)
                // MUST be Lax, never Strict: the OAuth callback is a top-level
                // navigation from Keycloak, which is cross-site whenever
                // Keycloak sits on a different registrable domain. Strict would
                // drop the cookie on exactly that hop and the user would land
                // back on stable mid-login. The session cookie is Lax for the
                // same reason (deviation D3).
                .sameSite("Lax");
    }

    /** True when the request already carries the routing cookie. */
    public boolean present(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return false;
        }
        for (Cookie cookie : cookies) {
            if (props.getCookieName().equals(cookie.getName())
                    && props.getCookieValue().equals(cookie.getValue())) {
                return true;
            }
        }
        return false;
    }
}
