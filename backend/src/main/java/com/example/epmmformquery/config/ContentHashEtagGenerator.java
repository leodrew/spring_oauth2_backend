package com.example.epmmformquery.config;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;

/**
 * Computes a content-based ETag for a static resource.
 *
 * WHY THIS EXISTS: the static handler serves everything with
 * {@code Cache-Control: no-cache}, which means "revalidate every time" — but
 * revalidation is only as good as the validator it revalidates against. The
 * only validator Spring emits by default is {@code Last-Modified}, and the
 * canary image is always built AFTER stable, so canary's files always carry
 * the newer timestamp. A user switched back from canary to stable sends
 * {@code If-Modified-Since: <canary's build time>}, stable's older files look
 * unmodified, stable answers 304, and the browser keeps running canary's
 * bytes. Hashing the content instead makes the validator describe what the
 * file IS rather than when it was built, so the two tracks can never be
 * confused for one another.
 *
 * The returned value is bare hex with no quotes; {@code
 * ResourceHttpRequestHandler} wraps it in the quotes the ETag header grammar
 * requires.
 *
 * NEVER LET THIS THROW. It runs on 100% of production static traffic, so a
 * resource it cannot read must degrade to "no validator" (null → Spring omits
 * the header, the browser refetches) rather than turning an asset into a 5xx.
 */
public class ContentHashEtagGenerator implements Function<Resource, String> {

    private static final Logger log = LoggerFactory.getLogger(ContentHashEtagGenerator.class);

    /**
     * Hex chars kept from the SHA-256 digest. 16 is 64 bits — far past the
     * point where an accidental collision between two builds of the same file
     * is worth worrying about, and it keeps the header short.
     */
    private static final int HEX_LENGTH = 16;

    private static final int BUFFER_SIZE = 8192;

    /**
     * Hashing every asset on every request would read the whole bundle off
     * the classpath per page load. Resources are served out of the jar and
     * cannot change while the JVM runs, so there is nothing to invalidate and
     * the map is bounded by the number of files in the bundle. (Under an
     * exploded classpath in local dev, editing a file in place will not be
     * picked up until restart — acceptable for a dev-only path.)
     */
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    @Override
    public String apply(Resource resource) {
        if (resource == null) {
            return null;
        }
        try {
            // computeIfAbsent runs the mapping function at most once per key,
            // which is what makes this a memo rather than a cache-aside race.
            // A null return is not stored, so an unreadable resource is
            // retried instead of being permanently poisoned.
            return this.cache.computeIfAbsent(cacheKey(resource), key -> hash(resource, key));
        }
        catch (RuntimeException ex) {
            log.warn("Could not derive an ETag cache key for a static resource; "
                    + "serving it without a validator", ex);
            return null;
        }
    }

    /**
     * Resources served from a jar answer getURL() fine. Anything that does not
     * (a ByteArrayResource, a test double) still needs a stable key, and
     * getDescription() is the contract's non-null fallback identity.
     */
    private String cacheKey(Resource resource) {
        try {
            return resource.getURL().toString();
        }
        catch (IOException | RuntimeException ex) {
            return resource.getDescription();
        }
    }

    private String hash(Resource resource, String key) {
        try (InputStream in = resource.getInputStream()) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest()).substring(0, HEX_LENGTH);
        }
        catch (IOException | NoSuchAlgorithmException | RuntimeException ex) {
            log.warn("Could not read {} to compute an ETag; serving it without a validator", key, ex);
            return null;
        }
    }
}
