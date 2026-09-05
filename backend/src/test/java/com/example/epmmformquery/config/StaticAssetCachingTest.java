package com.example.epmmformquery.config;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Guards the HTTP cache-validation contract for the SPA bundle.
 *
 * THE BUG THIS PINS DOWN: static resources are served {@code no-cache}, i.e.
 * "revalidate every time" — but with a {@code Last-Modified} validator the
 * revalidation answers the wrong question. The canary image is always built
 * after stable, so canary's files always carry the newer timestamp; a user
 * moved back from canary to stable revalidates with
 * {@code If-Modified-Since: <canary build time>}, stable's older files look
 * unmodified, stable answers 304, and the browser keeps running canary's
 * bytes on the stable pod. Validating on content instead makes the answer
 * describe the file rather than the build clock.
 *
 * {@code farFutureIfModifiedSinceStillServesTheAsset} is the regression test:
 * it fails (304) against the pre-fix configuration.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class StaticAssetCachingTest {

    /** Test-only file under src/test/resources at the same classpath base as the bundle. */
    private static final String ASSET = "/gui_epmmFormQuery/web/assets/test-asset.js";

    /** No such file — the resolver's SPA fallback serves index.html for it. */
    private static final String SPA_ROUTE = "/gui_epmmFormQuery/web/some/client/route";

    @Autowired MockMvc mockMvc;

    @Test
    void farFutureIfModifiedSinceStillServesTheAsset() throws Exception {
        // Exactly the canary-to-stable case: the browser holds a validator
        // newer than the file it is asking about. Answering 304 here is the bug.
        long farFuture = Instant.now().plus(Duration.ofDays(3650)).toEpochMilli();

        mockMvc.perform(get(ASSET).with(oauth2Login())
                        .header(HttpHeaders.IF_MODIFIED_SINCE, farFuture))
                .andExpect(status().isOk());
    }

    @Test
    void assetCarriesAnEtagAndNoLastModified() throws Exception {
        mockMvc.perform(get(ASSET).with(oauth2Login()))
                .andExpect(status().isOk())
                .andExpect(header().exists(HttpHeaders.ETAG))
                .andExpect(header().doesNotExist(HttpHeaders.LAST_MODIFIED));
    }

    @Test
    void matchingIfNoneMatchIsAnswered304() throws Exception {
        String etag = etagOf(ASSET);

        mockMvc.perform(get(ASSET).with(oauth2Login())
                        .header(HttpHeaders.IF_NONE_MATCH, etag))
                .andExpect(status().isNotModified());
    }

    @Test
    void nonMatchingIfNoneMatchIsAnswered200() throws Exception {
        // What a track switch now looks like: different content, different
        // ETag, so the pod actually re-sends its own bytes.
        mockMvc.perform(get(ASSET).with(oauth2Login())
                        .header(HttpHeaders.IF_NONE_MATCH, "\"0000000000000000\""))
                .andExpect(status().isOk());
    }

    @Test
    void indexHtmlServedThroughTheSpaFallbackCarriesAnEtagAndNoLastModified() throws Exception {
        // index.html is the one file that MUST revalidate correctly — it is
        // what names the hashed asset files for the rest of the page load.
        mockMvc.perform(get(SPA_ROUTE).with(oauth2Login()))
                .andExpect(status().isOk())
                .andExpect(header().exists(HttpHeaders.ETAG))
                .andExpect(header().doesNotExist(HttpHeaders.LAST_MODIFIED));
    }

    @Test
    void assetIsStillServedNoCache() throws Exception {
        mockMvc.perform(get(ASSET).with(oauth2Login()))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-cache"));
    }

    @Test
    void indexHtmlIsStillServedNoCache() throws Exception {
        mockMvc.perform(get(SPA_ROUTE).with(oauth2Login()))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-cache"));
    }

    private String etagOf(String path) throws Exception {
        String etag = mockMvc.perform(get(path).with(oauth2Login()))
                .andReturn().getResponse().getHeader(HttpHeaders.ETAG);
        assertThat(etag).as("ETag for %s", path).isNotNull();
        return etag;
    }
}
