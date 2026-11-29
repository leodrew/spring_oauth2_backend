package com.example.epmmformquery.config;

/**
 * Turns {@code app.context-prefix} into a cookie Path.
 *
 * An empty prefix (root-path deployment) must become "/" explicitly. Used as a
 * Path as-is, "" means NO Path attribute, and the browser defaults it to the
 * directory of whichever URI set the cookie, so the issue (e.g. on
 * /login/oauth2/code/keycloak) and the clear (on /logout, /canary/leave) land
 * on different Paths and the clear never deletes the cookie. Guard:
 * RootPathDeploymentTest.
 */
public final class ContextPrefix {

    private ContextPrefix() {
    }

    /** The prefix itself, or "/" when the app is deployed at the root. */
    public static String cookiePath(String contextPrefix) {
        return (contextPrefix == null || contextPrefix.isEmpty()) ? "/" : contextPrefix;
    }
}
