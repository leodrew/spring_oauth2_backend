package com.example.epmmformquery.canary;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Binds the real application.yml, not a fixture.
 *
 * The paths here are built from ${app.context-prefix}, and a typo in one of
 * those placeholders would not fail startup — it would just route users to a
 * URL that does not exist, or scope the routing cookie somewhere the browser
 * never sends it back from. Neither shows up as an error.
 */
@SpringBootTest
@ActiveProfiles("test")
class CanaryPropertiesBindingTest {

    @Autowired
    CanaryProperties props;

    @Test
    void defaultsKeepEveryPodOnStable() {
        // Nothing sets APP_CANARY_ENABLED or APP_TRACK in tests, so this is
        // what a pod with no canary configuration at all resolves to.
        assertThat(props.isEnabled()).isFalse();
        assertThat(props.getTrack()).isEqualTo("stable");
        assertThat(props.isCanaryTrack()).isFalse();
    }

    @Test
    void pathsAreDerivedFromTheContextPrefix() {
        assertThat(props.getEntryPath()).isEqualTo("/gui_epmmFormQuery/web/");
        assertThat(props.getCookiePath()).isEqualTo("/gui_epmmFormQuery");
        // Also the permitAll entry in SecurityConfig and the pass-through in
        // CanaryEvictionFilter — all three read this one value, so a typo here
        // does not just 404, it un-permits the escape hatch.
        assertThat(props.getLeavePath()).isEqualTo("/gui_epmmFormQuery/canary/leave");
    }

    @Test
    void cookiePathDefaultsToTheContextPrefixWhenTheKeyIsMissing() {
        // Production ConfigMaps REPLACE the jar's application.yml, so the
        // ${app.context-prefix} line above never reaches a pod whose ConfigMap
        // forgot cookie-path — the Java default is what it gets. Bind app.canary.*
        // from a source that sets everything EXCEPT cookie-path to prove that
        // default is the context prefix and not "/": a "/" cookie is one that
        // CanaryCookies.clear() (Path=/gui_epmmFormQuery) can never replace.
        Map<String, String> withoutCookiePath = Map.of(
                "app.canary.enabled", "true",
                "app.canary.track", "canary",
                "app.canary.cookie-name", "canary",
                "app.canary.cookie-value", "always",
                "app.canary.cookie-max-age", "8h");
        CanaryProperties bound = new Binder(new MapConfigurationPropertySource(withoutCookiePath))
                .bind("app.canary", CanaryProperties.class)
                .get();

        assertThat(bound.isEnabled()).isTrue(); // the source really was bound
        assertThat(bound.getCookiePath()).isEqualTo("/gui_epmmFormQuery");
    }

    @Test
    void cookieMatchesTheVirtualServiceRule() {
        // base/03-virtualservice.yaml matches on: canary=always
        assertThat(props.getCookieName()).isEqualTo("canary");
        assertThat(props.getCookieValue()).isEqualTo("always");
        assertThat(props.getCookieMaxAge()).isEqualTo(Duration.ofHours(8));
    }

    @Test
    void rosterPathMatchesTheDeploymentMount() {
        // The Deployments mount the ConfigMap as a directory at /app/canary.
        assertThat(props.getRosterFile().toString().replace('\\', '/'))
                .isEqualTo("/app/canary/pilot-users.txt");
    }
}
