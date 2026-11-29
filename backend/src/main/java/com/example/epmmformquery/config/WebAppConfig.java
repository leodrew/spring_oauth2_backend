package com.example.epmmformquery.config;

import java.io.IOException;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

/**
 * Serves the Vite-built React SPA bundle from the classpath, with SPA fallback
 * to index.html for client-side routes (paths whose last segment has no dot —
 * see looksLikeFile below for why that is a dot rule and not an allow-list).
 *
 * CACHE HEADERS AND THE CACHE VALIDATOR ARE SET HERE AND NOWHERE ELSE.
 * noCache() means "store it, but revalidate every time", which is what makes
 * canary track switching safe: index.html is always fetched from whichever pod
 * the routing cookie selected, so a browser can never render one track's HTML
 * against the other track's assets. Vite's content-hashed filenames make that
 * doubly true.
 *
 * The pairing of setEtagGenerator + setUseLastModified(false) is load-bearing
 * and must stay together — see the comments on the registration below. Do not
 * re-enable Last-Modified for these resources.
 *
 * If you ever want long-lived caching for hashed assets, you must remove
 * setCacheControl in the SAME change that introduces a header-setting filter.
 * ResourceHttpRequestHandler applies its cache control via
 * WebContentGenerator.prepareResponse(), which calls response.setHeader() —
 * it REPLACES whatever a filter set earlier, so adding a filter on its own
 * would silently do nothing.
 */
@Configuration
public class WebAppConfig implements WebMvcConfigurer {

    @Value("${app.frontend.url-prefix:/gui_epmmFormQuery/web}")
    private String urlPrefix;

    @Value("${app.frontend.resource-location:classpath:/gui_epmmFormQuery/web/}")
    private String resourceLocation;

    @Value("${app.frontend.index-path:/gui_epmmFormQuery/web/index.html}")
    private String indexPath;

    @Value("${app.frontend.classpath-base:gui_epmmFormQuery/web}")
    private String classpathBase;

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler(urlPrefix + "/**")
                .addResourceLocations(resourceLocation)
                .setCacheControl(CacheControl.noCache())
                // noCache() only buys revalidation; the VALIDATOR decides what
                // revalidation answers. Last-Modified answers "was this file
                // built before your copy?", and since canary is always built
                // after stable, stable's files always look older — a user moved
                // back to stable gets 304s and keeps running canary's bytes.
                // Hashing the content answers "is this the same file?" instead,
                // which is the question a track switch is actually asking.
                .setEtagGenerator(new ContentHashEtagGenerator())
                // Both validators would be emitted otherwise, and a browser
                // holding only If-Modified-Since (or a proxy that prefers it)
                // would still be answered by the build clock. Turning it off is
                // half the fix, not a tidy-up.
                //
                // NOTE: spring.web.resources.cache.use-last-modified would NOT
                // do this — that property configures Boot's auto-registered
                // handler, and this handler is registered manually right here.
                .setUseLastModified(false)
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource getResource(String path, Resource location) throws IOException {
                        // 0. SPA at the root: backend namespaces are never React
                        //    routes, so an unmapped one is a genuine 404.
                        if (isBackendNamespaceAtRoot(path)) return null;

                        // 1. Direct lookup in resourceLocation
                        Resource r = location.createRelative(path);
                        if (r.exists() && r.isReadable()) return r;

                        // 2. Classpath fallback
                        Resource cp = new ClassPathResource(classpathBase + "/" + path);
                        if (cp.exists() && cp.isReadable()) return cp;

                        // 3. Asset path-stripping fallback, then a genuine 404
                        if (looksLikeFile(path)) {
                            if (path.contains("/")) {
                                String[] segs = path.split("/");
                                for (int i = 1; i < segs.length; i++) {
                                    String stripped = String.join("/",
                                            java.util.Arrays.copyOfRange(segs, i, segs.length));
                                    Resource alt = new ClassPathResource(classpathBase + "/" + stripped);
                                    if (alt.exists() && alt.isReadable()) return alt;
                                }
                            }
                            return null;   // genuine 404 for a missing file
                        }

                        // 4. SPA route → index.html
                        return new ClassPathResource(classpathBase + "/index.html");
                    }
                });
    }

    /**
     * A request is for a FILE when its last path segment contains a dot;
     * anything else is a client-side route and gets index.html.
     *
     * This deliberately replaced an extension allow-list. An allow-list gets
     * the answer wrong in the one direction that hides the failure: anything
     * it had not heard of was declared a route and answered with index.html
     * at 200, so a missing dart2js source map (main.dart.js.map), a .bin, a
     * .webmanifest — any output of a frontend toolchain nobody thought to add
     * to the set — came back as a page of HTML carrying a success status.
     * Nothing in the browser, a CDN or a health check reports that as broken.
     * One BFF has to serve React and dart2js identically, and it cannot do
     * that from a list of the extensions someone happened to know about.
     *
     * Only the LAST segment is inspected: /web/v1.2/settings is a route, so a
     * dotted directory earlier in the path must not 404 the page.
     *
     * The cost of the rule is the mirror case — a client-side route whose
     * last segment contains a dot (/web/users/jane.doe) 404s instead of
     * loading the SPA. That is the right way round: it fails loudly, the first
     * time the route is opened, and is fixed in the frontend's route design,
     * where the allow-list's failure was a silent blank page carrying a 200.
     */
    /**
     * First path segments the backend owns. Only consulted when the SPA is served
     * at the root (url-prefix ""), where its handler is /** and would otherwise
     * answer an API typo or a missing actuator endpoint with 200 index.html.
     * React routes must not use these names. Guard: RootPathDeploymentTest.
     */
    static final java.util.Set<String> BACKEND_NAMESPACES = java.util.Set.of(
            "rs", "actuator", "oauth2", "login", "logout", "page", "canary", "error");

    private boolean isBackendNamespaceAtRoot(String path) {
        if (!urlPrefix.isEmpty()) {
            return false;
        }
        String p = path.startsWith("/") ? path.substring(1) : path;
        int slash = p.indexOf('/');
        return BACKEND_NAMESPACES.contains(slash < 0 ? p : p.substring(0, slash));
    }

    private boolean looksLikeFile(String path) {
        int slash = path.lastIndexOf('/');
        String tail = slash < 0 ? path : path.substring(slash + 1);
        return tail.indexOf('.') >= 0;
    }
}
