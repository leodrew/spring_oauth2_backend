package com.example.epmmformquery.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.ByteArrayResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The generator's whole job is to make the HTTP validator describe the file's
 * CONTENT, so that stable and canary — built minutes apart from different
 * bytes — can never validate as each other. These tests pin the three
 * properties that guarantee that: content decides the value, unreadable
 * resources degrade instead of erroring, and the hash is computed once.
 *
 * ByteArrayResource is given an explicit description in every case because it
 * cannot answer getURL(), so the generator keys its memo on the description —
 * the default description is identical for all instances and two different
 * payloads would collide in the memo.
 */
class ContentHashEtagGeneratorTest {

    private final ContentHashEtagGenerator generator = new ContentHashEtagGenerator();

    @Test
    void differentContentProducesDifferentEtags() {
        String stable = this.generator.apply(resource("console.log('stable')", "stable/main.js"));
        String canary = this.generator.apply(resource("console.log('canary')", "canary/main.js"));

        assertThat(stable).isNotNull();
        assertThat(canary).isNotNull();
        assertThat(stable).isNotEqualTo(canary);
    }

    @Test
    void identicalContentProducesIdenticalEtags() {
        // Same bytes shipped in two different builds: an unchanged asset must
        // still validate as unchanged, otherwise no-cache would mean no-store
        // in practice and every track switch would refetch the whole bundle.
        String first = this.generator.apply(resource("body{margin:0}", "build-a/app.css"));
        String second = this.generator.apply(resource("body{margin:0}", "build-b/app.css"));

        assertThat(first).isNotNull().isEqualTo(second);
    }

    @Test
    void etagIsUnquotedShortHexBecauseSpringAddsTheQuotes() {
        String etag = this.generator.apply(resource("<html></html>", "index.html"));

        assertThat(etag).matches("[0-9a-f]{16}");
    }

    @Test
    void unreadableResourceYieldsNoValidatorRatherThanAnError() {
        // This code path runs on 100% of static traffic; a resource that
        // cannot be read must cost the response its ETag, not turn it into a
        // 500.
        UnreadableResource broken = new UnreadableResource();

        assertThatCode(() -> assertThat(this.generator.apply(broken)).isNull())
                .doesNotThrowAnyException();
    }

    @Test
    void hashesEachResourceOnlyOnce() {
        CountingResource asset = new CountingResource("console.log('x')", "assets/index-abc123.js");

        String first = this.generator.apply(asset);
        String second = this.generator.apply(asset);

        assertThat(first).isNotNull().isEqualTo(second);
        assertThat(asset.opens())
                .as("memoized, so the bundle is read once and not once per request")
                .isEqualTo(1);
    }

    private static ByteArrayResource resource(String content, String description) {
        return new ByteArrayResource(content.getBytes(StandardCharsets.UTF_8), description);
    }

    /** Counts stream opens so memoization can be asserted rather than assumed. */
    private static final class CountingResource extends ByteArrayResource {

        private final AtomicInteger opens = new AtomicInteger();

        CountingResource(String content, String description) {
            super(content.getBytes(StandardCharsets.UTF_8), description);
        }

        @Override
        public InputStream getInputStream() throws IOException {
            this.opens.incrementAndGet();
            return super.getInputStream();
        }

        int opens() {
            return this.opens.get();
        }
    }

    /** Stands in for a resource that vanished or is not readable at serve time. */
    private static final class UnreadableResource extends AbstractResource {

        @Override
        public String getDescription() {
            return "unreadable test resource";
        }

        @Override
        public InputStream getInputStream() throws IOException {
            throw new IOException("resource is gone");
        }
    }
}
