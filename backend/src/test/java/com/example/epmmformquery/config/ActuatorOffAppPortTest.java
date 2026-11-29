package com.example.epmmformquery.config;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Once actuator has its own management port, a LOGGED-IN user on the app port
 * must not reach it at all.
 *
 * {@link ManagementPortTest#actuatorIsNotServedOnTheAppPort()} can only send
 * anonymous requests, and the main chain answers those with a 302 to Keycloak
 * whether or not actuator is still mounted on 8080 — so it cannot tell "moved
 * away" from "still here, behind a login". This test logs in, so the only thing
 * left between the user and {@code mappings} (every route) is the endpoint not
 * existing on this port: 404. If the split is lost (management port equal to
 * the app port, or the key dropped from a ConfigMap) the request reaches the
 * endpoint and this goes red.
 *
 * The MockMvc context pins its own management port (the test profile folds it
 * onto the app port for the other MockMvc tests), so the HTTP check alone cannot
 * see the jar yml. {@link #theJarYmlPutsManagementOnItsOwnPort8081()} guards the
 * shipped key itself. Deployed ConfigMaps are guarded by dev/k8s validate.sh, not here.
 */
@SpringBootTest(properties = "management.server.port=18081")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ActuatorOffAppPortTest {

    @Autowired MockMvc mockMvc;

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/mappings", "/actuator/prometheus", "/actuator/info"})
    void loggedInUserGets404ForActuatorOnTheAppPort(String path) throws Exception {
        mockMvc.perform(get(path).with(oauth2Login()))
                .andExpect(status().isNotFound());
    }

    @Test
    void theJarYmlPutsManagementOnItsOwnPort8081() throws IOException {
        List<PropertySource<?>> docs = new YamlPropertySourceLoader()
                .load("jar-yml", new ClassPathResource("application.yml"));
        Object management = null;
        Object app = null;
        for (PropertySource<?> doc : docs) {
            if (management == null) management = doc.getProperty("management.server.port");
            if (app == null) app = doc.getProperty("server.port");
        }
        assertThat(String.valueOf(management)).isEqualTo("8081");
        assertThat(String.valueOf(app)).isNotEqualTo(String.valueOf(management));
    }
}
