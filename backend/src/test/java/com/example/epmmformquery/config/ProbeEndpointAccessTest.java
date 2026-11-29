package com.example.epmmformquery.config;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Guards that the Kubernetes probes can reach the actuator health endpoints
 * when the actuator lives under the context prefix.
 *
 * THE BUG THIS PINS DOWN: the app sets no {@code server.servlet.context-path}
 * (every URL carries the prefix explicitly), so the deployed manifests move the
 * actuator to {@code /gui_epmmFormQuery/actuator}. permitAll only listed the
 * UNPREFIXED health paths, so an unauthenticated kubelet probe got a 302 to
 * Keycloak. kubelet treats any 2xx/3xx as success (and follows the chain
 * to the Keycloak host — still a pass), which means a pod whose health is
 * DOWN still passes its probes: the probe checks nothing at all. Permitting the prefixed paths makes the probe hit the real
 * health indicator, so a broken pod actually fails.
 *
 * Kept deliberately narrow: ONLY health is opened. {@code mappings} lists every
 * route and {@code info} build details; those must keep requiring a login, and
 * {@link #otherActuatorEndpointsStillRequireLogin()} fails if someone widens the
 * entry to {@code /actuator/**}.
 *
 * Probes must also stay sessionless: the kubelet hits each pod every few
 * seconds and never sends a cookie back, so a probe that created a session
 * would leak one HttpSession per probe until timeout (8h).
 */
@SpringBootTest(properties = {
        "management.endpoints.web.base-path=/gui_epmmFormQuery/actuator",
        "management.endpoint.health.probes.enabled=true",
        "management.endpoints.web.exposure.include=health,info,mappings"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProbeEndpointAccessTest {

    private static final String PREFIXED_ACTUATOR = "/gui_epmmFormQuery/actuator";

    @Autowired MockMvc mockMvc;

    @Test
    void readinessProbeAnswers200WithoutLogin() throws Exception {
        assertProbeOpenAndSessionless(PREFIXED_ACTUATOR + "/health/readiness");
    }

    @Test
    void livenessProbeAnswers200WithoutLogin() throws Exception {
        assertProbeOpenAndSessionless(PREFIXED_ACTUATOR + "/health/liveness");
    }

    @Test
    void otherActuatorEndpointsStillRequireLogin() throws Exception {
        for (String endpoint : List.of("/mappings", "/info")) {
            MvcResult result = mockMvc.perform(get(PREFIXED_ACTUATOR + endpoint)).andReturn();

            assertThat(result.getResponse().getStatus())
                    .as("unauthenticated GET %s must not be served", endpoint)
                    .isEqualTo(302);
            assertThat(result.getResponse().getHeader(HttpHeaders.LOCATION))
                    .as("unauthenticated GET %s must be sent to the Keycloak login", endpoint)
                    .endsWith("/gui_epmmFormQuery/oauth2/authorization/keycloak");
        }
    }

    private void assertProbeOpenAndSessionless(String path) throws Exception {
        MvcResult result = mockMvc.perform(get(path)).andReturn();

        assertThat(result.getResponse().getStatus())
                .as("unauthenticated probe %s", path)
                .isEqualTo(200);
        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .as("probe %s must not issue a session cookie", path)
                .noneMatch(c -> c.startsWith("__Host-JSESSIONID=") || c.startsWith("JSESSIONID="));
        assertThat(result.getRequest().getSession(false))
                .as("probe %s must not create an HttpSession", path)
                .isNull();
    }
}
