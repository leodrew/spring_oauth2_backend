package com.example.epmmformquery.canary;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The routing cookie's Path when a ConfigMap omits {@code app.canary.cookie-path}.
 *
 * Production ConfigMaps REPLACE the jar's application.yml, so the yml's
 * {@code cookie-path: ${app.context-prefix}} never reaches a pod whose ConfigMap
 * forgot the key. The cookie must then follow the context prefix that pod
 * actually runs under — not "/" (which {@link CanaryCookies#clear()} could never
 * replace) and not a hard-coded copy of today's prefix (which goes stale the day
 * the prefix changes, with the same stuck-on-canary result).
 *
 * Seam: the Set-Cookie strings {@code issue()} and {@code clear()} produce — the
 * only thing the browser and the VirtualService ever see.
 */
class CanaryCookiePathTest {

    private static CanaryProperties boundWithoutCookiePath() {
        Map<String, String> configMap = Map.of(
                "app.canary.enabled", "true",
                "app.canary.track", "canary",
                "app.canary.cookie-name", "canary",
                "app.canary.cookie-value", "always");
        CanaryProperties bound = new Binder(new MapConfigurationPropertySource(configMap))
                .bind("app.canary", CanaryProperties.class)
                .get();
        assertThat(bound.isEnabled()).isTrue(); // the source really was bound
        return bound;
    }

    @Test
    void missingCookiePathFollowsTheContextPrefixOnIssueAndClear() {
        CanaryCookies cookies = new CanaryCookies(boundWithoutCookiePath(), "/other-app");

        assertThat(cookies.issue()).contains("Path=/other-app;");
        assertThat(cookies.clear()).contains("Path=/other-app;");
    }

    @Test
    void anExplicitCookiePathStillWins() {
        CanaryProperties props = boundWithoutCookiePath();
        props.setCookiePath("/explicit");

        assertThat(new CanaryCookies(props, "/other-app").issue()).contains("Path=/explicit;");
    }

    @Configuration
    @EnableConfigurationProperties(CanaryProperties.class)
    @Import(CanaryCookies.class)
    static class CookiesOnly {
    }

    /**
     * Worst case: the ConfigMap that replaced the yml carries neither
     * app.canary.cookie-path nor app.context-prefix. The real @Value default
     * decides, and it must still be the prefix, never a host-wide "/".
     */
    @Test
    void withBothKeysMissingTheCookieStaysUnderTheDefaultPrefixNotSlash() {
        new ApplicationContextRunner()
                .withUserConfiguration(CookiesOnly.class)
                .withPropertyValues("app.canary.enabled=true", "app.canary.track=canary")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    CanaryCookies cookies = ctx.getBean(CanaryCookies.class);
                    assertThat(cookies.issue()).contains("Path=/gui_epmmFormQuery;");
                    assertThat(cookies.clear()).contains("Path=/gui_epmmFormQuery;");
                });
    }
}
