// Test-only stand-in for a Vite-built asset. The real bundle is injected into
// the jar at Docker build time, so src/main/resources ships only index.html —
// StaticAssetCachingTest needs a non-index file under the same classpath base
// to exercise the asset branch of the resource handler.
export const marker = "static-asset-caching-test";
