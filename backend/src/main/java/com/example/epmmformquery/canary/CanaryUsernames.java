package com.example.epmmformquery.canary;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.user.OAuth2User;

/**
 * Resolves the roster key for an authenticated principal.
 *
 * WHY THIS EXISTS AS ITS OWN CLASS: this app sets
 * {@code user-name-attribute: sub}, so {@code Authentication.getName()}
 * returns the OIDC subject (a UUID), NOT the login name (review F15 — the
 * authorized-client store is keyed by getName(), and OIDC forbids relying on
 * preferred_username being stable or unique).
 *
 * The roster file is maintained by hand and holds login names, so every
 * component that consults it MUST resolve the username the same way. Reading
 * getName() in one place and getPreferredUsername() in another would let the
 * login-time switch and the request-time eviction disagree about the same
 * user, and the state machine would oscillate.
 *
 * Using preferred_username for ROUTING is acceptable even though F15 rules it
 * out for token storage: the worst case here is that a recycled login name
 * sees a canary build. It must never be used to key the token store.
 */
public final class CanaryUsernames {

    private CanaryUsernames() {
    }

    /**
     * @return the preferred_username claim, or null when there is no
     *         authenticated principal to resolve.
     */
    public static String of(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) {
            return null;
        }
        Object principal = auth.getPrincipal();
        if (principal instanceof OidcUser user) {
            String preferred = user.getPreferredUsername();
            if (preferred != null && !preferred.isBlank()) {
                return preferred;
            }
        }
        if (principal instanceof OAuth2User user
                && user.getAttribute("preferred_username") instanceof String preferred
                && !preferred.isBlank()) {
            return preferred;
        }
        // Fallback. In this app that is the OIDC sub, which will not match a
        // name-keyed roster — the fail-safe direction (user stays on stable).
        return auth.getName();
    }
}
