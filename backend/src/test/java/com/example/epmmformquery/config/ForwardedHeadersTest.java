package com.example.epmmformquery.config;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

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
 * Guards review F3a: TLS terminates in the Istio mesh, so the pod sees plain
 * HTTP and only {@code X-Forwarded-*} says the user is on https. With
 * {@code server.forward-headers-strategy: framework} honoured, {@code {baseUrl}}
 * in the OAuth2 redirect-uri resolves to https (Keycloak matches redirect URIs
 * exactly) and HSTS is emitted (Spring Security only sends it on a secure
 * request).
 *
 * Boot 4.2 deprecated that key for {@code server.request.header.forwarded.strategy}
 * (PRD K-10). A rename done on one side only, or a key Boot stops honouring,
 * drops forwarded-header handling with no error: login breaks in production
 * while every other test stays green. This test is the one that goes red.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ForwardedHeadersTest {

    @Autowired MockMvc mockMvc;

    @Test
    void authorizationRedirectUriUsesTheForwardedHttpsOrigin() throws Exception {
        MvcResult result = mockMvc.perform(get("/gui_epmmFormQuery/oauth2/authorization/keycloak")
                        .header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Host", "app.example.com")
                        .header("X-Forwarded-Port", "443"))
                .andReturn();

        String location = URLDecoder.decode(
                result.getResponse().getHeader(HttpHeaders.LOCATION), StandardCharsets.UTF_8);
        assertThat(location)
                .as("redirect_uri sent to Keycloak")
                .contains("redirect_uri=https://app.example.com/gui_epmmFormQuery/login/oauth2/code/keycloak");
    }

    @Test
    void hstsIsEmittedWhenTheForwardedProtoIsHttps() throws Exception {
        MvcResult result = mockMvc.perform(get("/gui_epmmFormQuery/rs/gui/ping")
                        .header("X-Forwarded-Proto", "https"))
                .andReturn();

        assertThat(result.getResponse().getHeader("Strict-Transport-Security"))
                .isEqualTo("max-age=31536000 ; includeSubDomains");
    }
}
