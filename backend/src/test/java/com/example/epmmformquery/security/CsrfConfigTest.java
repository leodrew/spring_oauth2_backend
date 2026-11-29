package com.example.epmmformquery.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * {@code @DirtiesContext}: spring-security-test's {@code csrf()} post-processor
 * permanently swaps the CsrfFilter's token repository in the context it runs
 * in for a session-backed one. Left in the shared cached context, every later
 * test's anonymous request mints an HttpSession that production never would,
 * and sessionless assertions elsewhere (PingControllerTest) fail or pass by
 * test order. Throwing this context away keeps the swap contained.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext
class CsrfConfigTest {

    @Autowired MockMvc mockMvc;

    @Test
    void csrfTokenIsExposedAsReadableCookieForTheSpa() throws Exception {
        // must stay readable by JS (double-submit), and prefix-scoped instead
        // of host-wide so sibling apps on the gateway host can't clobber it (F8)
        mockMvc.perform(get("/gui_epmmFormQuery/rs/gui/ping"))
                .andExpect(cookie().exists("XSRF-TOKEN"))
                .andExpect(cookie().httpOnly("XSRF-TOKEN", false))
                .andExpect(cookie().path("XSRF-TOKEN", "/gui_epmmFormQuery"));
    }

    @Test
    void apiPostWithoutCsrfTokenIsRejected() throws Exception {
        mockMvc.perform(post("/gui_epmmFormQuery/rs/anything").with(oauth2Login()))
                .andExpect(status().isForbidden());
    }

    @Test
    void apiPostWithCsrfTokenPassesSecurity() throws Exception {
        // No controller behind this path: passing security means 404, not 403
        mockMvc.perform(post("/gui_epmmFormQuery/rs/anything").with(oauth2Login()).with(csrf()))
                .andExpect(status().isNotFound());
    }
}
