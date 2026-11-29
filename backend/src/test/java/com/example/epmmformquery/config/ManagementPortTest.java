package com.example.epmmformquery.config;

import java.net.http.HttpClient;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the management-port split: actuator (probes, Prometheus scrape,
 * mappings) is served on its own port behind its own port-matched
 * SecurityFilterChain, and is NOT reachable on the user-facing app port.
 *
 * WHY A REAL SERVER: MockMvc has no notion of ports — every MockMvc request
 * claims local port 80 and runs against the main context only, so the
 * management child context (and the port matcher that selects the chain for
 * it) simply does not exist there. Only two real listening ports exercise the
 * thing that breaks: Boot applies the app's springSecurityFilterChain to the
 * management child context too, so without the dedicated chain a Prometheus
 * scrape (which never logs in) gets the main chain's 302 to Keycloak, and the
 * kubelet probes get the same 302 — which kubelet counts as success.
 *
 * Both ports are 0 (random) so the test never collides with a dev server; the
 * port matcher therefore must follow the ACTUAL bound management port, not
 * the configured number. Redirects are never followed, so a 302 is asserted as
 * a 302 and never disguised as the 200 of whatever it pointed at.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.port=0",
        "management.server.port=0"
})
@ActiveProfiles("test")
class ManagementPortTest {

    @LocalServerPort int appPort;

    @LocalManagementPort int managementPort;

    private final RestClient http = RestClient.builder()
            .requestFactory(new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build()))
            .build();

    @Test
    void readinessProbeIsServedOnTheManagementPortWithoutLogin() {
        assertManagementOk("/actuator/health/readiness");
    }

    @Test
    void livenessProbeIsServedOnTheManagementPortWithoutLogin() {
        assertManagementOk("/actuator/health/liveness");
    }

    @Test
    void prometheusScrapeIsServedWithTheTrackTagAndRequestMetrics() {
        // Record at least one app-port request so http_server_requests exists.
        assertThat(get(appPort, "/gui_epmmFormQuery/rs/gui/ping").getStatusCode().value()).isEqualTo(200);

        ResponseEntity<String> scrape = assertManagementOk("/actuator/prometheus");

        assertThat(scrape.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE))
                .as("a Prometheus scrape must get the text exposition format")
                .matches(ct -> ct.startsWith("text/plain") || ct.startsWith("application/openmetrics-text"));
        assertThat(scrape.getBody())
                .as("every meter carries the track tag, so canary and stable can be compared")
                .contains("track=\"stable\"")
                .as("every meter carries the application tag that docs/observability.md queries on")
                .contains("application=\"pmc-epmmformquerygui\"")
                .contains("http_server_requests");
    }

    @Test
    void mappingsIsServedOnTheManagementPort() {
        assertManagementOk("/actuator/mappings");
    }

    @Test
    void actuatorIsNotServedOnTheAppPort() {
        for (String path : List.of("/actuator/prometheus", "/gui_epmmFormQuery/actuator/prometheus")) {
            assertThat(get(appPort, path).getStatusCode().value())
                    .as("GET %s on the app port must not serve the scrape", path)
                    .isNotEqualTo(200);
        }
    }

    @Test
    void appEndpointsStillAnswerOnTheAppPort() {
        assertThat(get(appPort, "/gui_epmmFormQuery/rs/gui/ping").getStatusCode().value()).isEqualTo(200);
    }

    private ResponseEntity<String> assertManagementOk(String path) {
        ResponseEntity<String> response = get(managementPort, path);
        assertThat(response.getStatusCode().value())
                .as("management GET %s (Location: %s)", path, response.getHeaders().getLocation())
                .isEqualTo(200);
        assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE))
                .as("management GET %s must stay sessionless and cookieless", path)
                .isNullOrEmpty();
        return response;
    }

    private ResponseEntity<String> get(int port, String path) {
        return http.get()
                .uri("http://localhost:" + port + path)
                .retrieve()
                .onStatus(status -> true, (request, response) -> { })
                .toEntity(String.class);
    }
}
