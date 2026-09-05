package com.example.epmmformquery.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Guards the rule that decides "client-side route" from "file request" in the
 * SPA fallback (see {@link WebAppConfig}).
 *
 * THE BUG THIS PINS DOWN: the fallback used to consult a hardcoded extension
 * allow-list, so anything it had not heard of was declared a route and answered
 * with index.html at 200. A dart2js build's {@code main.dart.js.map} is the
 * clearest case — a missing source map came back as a page of HTML with a
 * success status, so the browser's devtools, the CDN and any health check all
 * saw "fine" while the file was simply not there. The same held for
 * {@code .bin}, {@code .webmanifest} and every future build output nobody
 * remembered to add to the set.
 *
 * The three {@code missing*} tests below fail (200 + index.html) against the
 * pre-fix allow-list; {@code missingJs} does not, because "js" happened to be
 * one of the extensions somebody had listed. That split is the point: the
 * old rule was right only about the outputs it had been told about.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SpaFallbackTest {

    private static final String WEB = "/gui_epmmFormQuery/web";

    /** Marker text from src/main/resources/.../web/index.html. */
    private static final String INDEX_MARKER = "SPA placeholder";

    @Autowired MockMvc mockMvc;

    @Test
    void deepClientRouteIsServedIndexHtml() throws Exception {
        // No dot in any segment → a React Router / go_router path, not a file.
        mockMvc.perform(get(WEB + "/some/deep/route").with(oauth2Login()))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString(INDEX_MARKER)));
    }

    @Test
    void missingJsIs404() throws Exception {
        mockMvc.perform(get(WEB + "/missing.js").with(oauth2Login()))
                .andExpect(status().isNotFound());
    }

    @Test
    void missingDartSourceMapIs404() throws Exception {
        // The dart2js case. "map" was never in the allow-list, so this used to
        // be served as index.html with a 200.
        mockMvc.perform(get(WEB + "/missing.dart.js.map").with(oauth2Login()))
                .andExpect(status().isNotFound());
    }

    @Test
    void missingBinIs404() throws Exception {
        mockMvc.perform(get(WEB + "/missing.bin").with(oauth2Login()))
                .andExpect(status().isNotFound());
    }

    @Test
    void missingWebmanifestIs404() throws Exception {
        mockMvc.perform(get(WEB + "/missing.webmanifest").with(oauth2Login()))
                .andExpect(status().isNotFound());
    }

    @Test
    void missingNestedFileIs404() throws Exception {
        // Exercises the path-stripping branch on a file that cannot be found by
        // stripping either: it must end in a 404, not fall through to index.html.
        mockMvc.perform(get(WEB + "/assets/nested/missing.css").with(oauth2Login()))
                .andExpect(status().isNotFound());
    }

    @Test
    void assetPathStrippingFallbackStillResolves() throws Exception {
        // /web/<unknown-prefix>/assets/test-asset.js does not exist at that
        // path; the resolver drops leading segments until the tail matches a
        // real classpath resource. This is how a bundle built with a different
        // base href still loads, so the dot rule must not disturb it.
        mockMvc.perform(get(WEB + "/build/output/assets/test-asset.js").with(oauth2Login()))
                .andExpect(status().isOk())
                .andExpect(content().string(
                        org.hamcrest.Matchers.containsString("static-asset-caching-test")));
    }

    @Test
    void directoryStyleRouteWithADottedParentSegmentIsStillARoute() throws Exception {
        // Only the LAST segment decides. A dot earlier in the path (a version
        // prefix, say) must not turn a client-side route into a 404.
        mockMvc.perform(get(WEB + "/v1.2/settings").with(oauth2Login()))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString(INDEX_MARKER)));
    }
}
