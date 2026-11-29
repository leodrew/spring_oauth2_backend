package com.example.epmmformquery.canary;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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

    // The missing-cookie-path fallback is tested at the cookie seam, with a
    // non-default prefix: CanaryCookiePathTest.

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
