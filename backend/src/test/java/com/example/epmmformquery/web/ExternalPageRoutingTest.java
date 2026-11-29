package com.example.epmmformquery.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * The external pages are where the app SENDS people when it is done with
 * them: Keycloak's post-logout redirect lands on {prefix}/page/logged-out and
 * Spring Security forwards a denied user to {prefix}/page/access-denied. Both
 * URLs are built from app.context-prefix, and there is no
 * server.servlet.context-path, so the controller must carry the prefix in its
 * own mapping — when it was mapped at a bare "/page" every one of those
 * hand-offs answered 404 (the permitAll entry for {prefix}/page/** let the
 * request through to a handler that did not exist).
 *
 * No page files exist under the test working dir, so the controller serves
 * its emergency HTML — which is exactly the "never a 404, always HTML" path.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ExternalPageRoutingTest {

    @Autowired MockMvc mockMvc;

    @Test
    void loggedOutPageRendersUnderThePrefixWithoutLogin() throws Exception {
        MvcResult result = mockMvc.perform(get("/gui_epmmFormQuery/page/logged-out")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(MediaType.parseMediaType(result.getResponse().getContentType())
                .isCompatibleWith(MediaType.TEXT_HTML)).isTrue();
    }

    @Test
    void accessDeniedPageRendersUnderThePrefixWithoutLogin() throws Exception {
        MvcResult result = mockMvc.perform(get("/gui_epmmFormQuery/page/access-denied")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(MediaType.parseMediaType(result.getResponse().getContentType())
                .isCompatibleWith(MediaType.TEXT_HTML)).isTrue();
    }

    @Test
    void theUnprefixedPathIsNotServed() throws Exception {
        // Nothing in the app links here; answering it would mean the mapping
        // and the URLs the app hands out have drifted apart again.
        MvcResult result = mockMvc.perform(get("/page/logged-out")).andReturn();

        assertThat(result.getResponse().getStatus()).isNotEqualTo(200);
    }
}
