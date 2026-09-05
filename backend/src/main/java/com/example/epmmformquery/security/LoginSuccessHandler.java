package com.example.epmmformquery.security;

import java.io.IOException;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.web.savedrequest.RequestCache;

import com.example.epmmformquery.canary.CanarySwitch;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Updated from v4 baseline: now sets the "ea_login_hint" cookie after a
 * successful login. Next time this browser visits without a session, the
 * SilentAuthRequestResolver will see the cookie and add prompt=none to the
 * authorization request, triggering Scenario B silent re-auth.
 *
 * Cookie is HttpOnly + Secure to mitigate XSS / CSRF amplification.
 * Value is just "1" — we don't need to store anything sensitive; the
 * presence of the cookie is the signal.
 *
 * It also carries the canary track switch (see CanarySwitch). That lives here,
 * rather than in a second success handler registered on oauth2Login, precisely
 * because a second handler would REPLACE this one and take the hint cookie
 * with it — silently disabling silent re-auth. Keep this the only success
 * handler.
 */
public class LoginSuccessHandler extends SavedRequestAwareAuthenticationSuccessHandler {

    private final String hintCookieName;
    private final int hintCookieMaxAge;
    private final String cookiePath;
    private final boolean cookieSecure;
    private final CanarySwitch canarySwitch;
    @SuppressWarnings("unused")  // retained for future per-user logic (e.g. token introspection)
    private final OAuth2AuthorizedClientRepository authorizedClientRepository;

    public LoginSuccessHandler(RequestCache requestCache,
                               String defaultTargetUrl,
                               OAuth2AuthorizedClientRepository authorizedClientRepository,
                               String hintCookieName,
                               int hintCookieMaxAge,
                               String cookiePath,
                               boolean cookieSecure,
                               CanarySwitch canarySwitch) {
        super.setRequestCache(requestCache);
        super.setDefaultTargetUrl(defaultTargetUrl);
        this.authorizedClientRepository = authorizedClientRepository;
        this.hintCookieName = hintCookieName;
        this.hintCookieMaxAge = hintCookieMaxAge;
        this.cookiePath = cookiePath;
        this.cookieSecure = cookieSecure;
        this.canarySwitch = canarySwitch;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request,
                                        HttpServletResponse response,
                                        Authentication authentication)
            throws ServletException, IOException {

        Cookie hint = new Cookie(hintCookieName, "1");
        hint.setMaxAge(hintCookieMaxAge);
        hint.setPath(cookiePath);
        hint.setHttpOnly(true);
        hint.setSecure(cookieSecure);
        // explicit rather than browser-default Lax (review F6); the servlet
        // session.cookie.same-site property only covers the session cookie
        hint.setAttribute("SameSite", "Lax");
        response.addCookie(hint);

        // Canary routing is evaluated AFTER the hint cookie is written, so a
        // user who gets redirected across tracks still carries it and their
        // re-authentication on the other pod stays silent (prompt=none).
        // Returns true only when it has already written cookie + redirect.
        if (canarySwitch.applyOnLoginSuccess(request, response, authentication)) {
            return;
        }

        super.onAuthenticationSuccess(request, response, authentication);
    }
}
