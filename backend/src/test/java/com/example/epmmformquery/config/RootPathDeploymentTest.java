package com.example.epmmformquery.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.util.ReflectionTestUtils;

import com.example.epmmformquery.canary.CanaryPilotRoster;
import com.example.epmmformquery.security.KeycloakLogoutSuccessHandler;
import com.example.epmmformquery.security.LoginSuccessHandler;
import com.example.epmmformquery.security.SilentAuthFailureHandler;

import jakarta.servlet.http.Cookie;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A root-path deployment: {@code app.context-prefix: ""}, with the SPA at "/"
 * ({@code app.frontend.url-prefix: ""}) and React Router owning every
 * business route. Some BFFs are packaged this way.
 *
 * The routes are all {@code contextPrefix + "/..."}, so they only need proving.
 * Cookies are the trap. An empty prefix used as a cookie Path means NO Path
 * attribute, and the browser then defaults it to the directory of the request
 * URI. A cookie issued on {@code /login/oauth2/code/keycloak} gets Path
 * {@code /login/oauth2/code}, and the clear sent from {@code /logout} or
 * {@code /canary/leave} defaults to a different Path, so it can never delete it.
 * That is the US-007 stuck-cookie failure through another door. At root the
 * app owns the whole host, so every app cookie must say Path=/ explicitly, on
 * issue and on clear alike.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RootPathDeploymentTest {

    private static final String INDEX_MARKER = "SPA placeholder";

    @TempDir static Path rosterDir;

    @DynamicPropertySource
    static void rootPathWithCanaryOn(DynamicPropertyRegistry registry) throws IOException {
        Path roster = rosterDir.resolve("pilot-users.txt");
        Files.writeString(roster, "pilot\n");
        registry.add("app.context-prefix", () -> "");
        registry.add("app.frontend.url-prefix", () -> "");
        registry.add("app.canary.entry-path", () -> "/");
        registry.add("app.canary.enabled", () -> "true");
        registry.add("app.canary.track", () -> "stable");
        registry.add("app.canary.roster-file", roster::toString);
    }

    @Autowired MockMvc mockMvc;
    @Autowired CanaryPilotRoster roster;
    @Autowired LoginSuccessHandler loginSuccessHandler;
    @Autowired SilentAuthFailureHandler silentAuthFailureHandler;
    @Autowired KeycloakLogoutSuccessHandler logoutSuccessHandler;

    @BeforeEach
    void loadRoster() {
        // reload() is package-private and @Scheduled(initialDelay=0) runs async;
        // load the roster now so the login test does not race the scheduler.
        ReflectionTestUtils.invokeMethod(roster, "reload");
    }

    // --- routing at the root ----------------------------------------------

    @Test
    void pingIsServedAtTheRootWithoutLoginOrSession() throws Exception {
        mockMvc.perform(get("/rs/gui/ping"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"status\":\"ok\"")))
                .andExpect(request().sessionAttributeDoesNotExist("SPRING_SECURITY_CONTEXT"));
    }

    @Test
    void healthProbeIsNotSentToLogin() throws Exception {
        int code = mockMvc.perform(get("/actuator/health")).andReturn().getResponse().getStatus();
        assertThat(code).isNotEqualTo(302);
    }

    @Test
    void externalPagesAreServedAtTheRoot() throws Exception {
        mockMvc.perform(get("/page/logged-out")).andExpect(status().isOk());
    }

    @Test
    void anonymousApiCallsGet401NotARedirect() throws Exception {
        mockMvc.perform(get("/rs/anything")).andExpect(status().isUnauthorized());
    }

    @Test
    void anonymousSpaRouteGoesToTheRootAuthorizationEndpoint() throws Exception {
        mockMvc.perform(get("/sales/report").header("Accept", "text/html"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", endsWith("/oauth2/authorization/keycloak")));
    }

    @Test
    void authorizationRequestCarriesTheRootCallback() throws Exception {
        String location = mockMvc.perform(get("/oauth2/authorization/keycloak"))
                .andExpect(status().isFound())
                .andReturn().getResponse().getRedirectedUrl();
        assertThat(location).contains("redirect_uri=http://localhost/login/oauth2/code/keycloak");
    }

    /**
     * The MockMvc case above runs under the test profile, whose
     * application-test.yml sets its own redirect-uri, so it cannot see the jar
     * yml. This reads the SHIPPED value: a literal prefix there sends Keycloak
     * back to /gui_epmmFormQuery/login/... while the callback matcher listens on
     * ${app.context-prefix}/login/oauth2/code/*, and a root login never completes.
     */
    @Test
    void theJarYmlBuildsTheRedirectUriFromTheContextPrefix() throws IOException {
        Object redirectUri = null;
        for (PropertySource<?> doc : new YamlPropertySourceLoader()
                .load("jar-yml", new ClassPathResource("application.yml"))) {
            if (redirectUri == null) {
                redirectUri = doc.getProperty(
                        "spring.security.oauth2.client.registration.keycloak.redirect-uri");
            }
        }
        assertThat(String.valueOf(redirectUri))
                .isEqualTo("{baseUrl}${app.context-prefix}/login/oauth2/code/{registrationId}");
    }

    // --- SPA at the root ---------------------------------------------------

    @Test
    void aReactRouteServesIndexHtml() throws Exception {
        mockMvc.perform(get("/sales/report").with(oauth2Login()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(INDEX_MARKER)));
    }

    @Test
    void aMissingFileIsA404NotIndexHtml() throws Exception {
        mockMvc.perform(get("/missing.js").with(oauth2Login())).andExpect(status().isNotFound());
    }

    @Test
    void theSpaFallbackDoesNotSwallowTheBackend() throws Exception {
        mockMvc.perform(get("/rs/gui/ping").with(oauth2Login()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"status\":\"ok\"")));
    }

    /**
     * At the root the SPA handler is /**, so without a reserved list every path
     * the backend does not map would answer 200 index.html: an API typo would
     * hand fetch() HTML, and actuator would look present on the app port. These
     * backend namespaces must 404 instead, and so cannot be React routes.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "/rs/no-such-endpoint", "/rs/gui/typo", "/actuator/env", "/oauth2/typo",
            "/login/typo", "/logout/typo", "/page/a/b", "/canary/typo", "/error/typo"})
    void unmappedBackendPathsAre404NotIndexHtml(String path) throws Exception {
        MvcResult r = mockMvc.perform(get(path).with(oauth2Login())).andReturn();
        assertThat(r.getResponse().getStatus()).as(path).isEqualTo(404);
        assertThat(r.getResponse().getContentAsString()).as(path).doesNotContain(INDEX_MARKER);
    }

    // --- every app cookie is Path=/ on issue AND clear ----------------------

    private static Authentication authAs(String preferredUsername) {
        OidcIdToken idToken = new OidcIdToken("id-token",
                Instant.now(), Instant.now().plusSeconds(300),
                Map.of("sub", "6f1e6b2c-0000-4a11-9d33-abcdef123456",
                       "preferred_username", preferredUsername));
        DefaultOidcUser user = new DefaultOidcUser(
                List.of(new SimpleGrantedAuthority("OIDC_USER")), idToken, "sub");
        return new OAuth2AuthenticationToken(user, user.getAuthorities(), "keycloak");
    }

    private static String pathOf(MockHttpServletResponse res, String name) {
        Cookie c = res.getCookie(name);
        assertThat(c).as("Set-Cookie %s", name).isNotNull();
        return c.getPath();
    }

    @Test
    void xsrfTokenCookieIsRootScoped() throws Exception {
        MvcResult r = mockMvc.perform(get("/rs/gui/ping")).andReturn();
        assertThat(pathOf(r.getResponse(), "XSRF-TOKEN")).isEqualTo("/");
    }

    @Test
    void loginIssuesHintAndCanaryCookiesAtRoot() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        loginSuccessHandler.onAuthenticationSuccess(
                new MockHttpServletRequest("GET", "/login/oauth2/code/keycloak"), res, authAs("pilot"));

        assertThat(pathOf(res, "ea_login_hint")).isEqualTo("/");
        assertThat(pathOf(res, "canary")).isEqualTo("/");
        assertThat(res.getRedirectedUrl()).isEqualTo("/");
    }

    @Test
    void canaryLeaveClearsAtRoot() throws Exception {
        MvcResult r = mockMvc.perform(get("/canary/leave").cookie(new Cookie("canary", "always")))
                .andReturn();
        assertThat(pathOf(r.getResponse(), "canary")).isEqualTo("/");
    }

    @Test
    void logoutClearsTheHintAtRoot() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        logoutSuccessHandler.onLogoutSuccess(
                new MockHttpServletRequest("POST", "/logout"), res, authAs("pilot"));
        assertThat(pathOf(res, "ea_login_hint")).isEqualTo("/");
    }

    @Test
    void silentAuthFailureClearsTheHintAtRoot() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        silentAuthFailureHandler.onAuthenticationFailure(
                new MockHttpServletRequest("GET", "/login/oauth2/code/keycloak"), res,
                new OAuth2AuthenticationException(new OAuth2Error("login_required")));
        assertThat(pathOf(res, "ea_login_hint")).isEqualTo("/");
        assertThat(res.getRedirectedUrl()).isEqualTo("/oauth2/authorization/keycloak");
    }
}
