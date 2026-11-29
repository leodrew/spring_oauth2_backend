# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this workspace is

The Maven project now lives in **`backend/`** — a real, compilable Spring Boot source tree (Spring Boot 4.2.x / Spring Security 7.2.x / Java 17 / Keycloak OIDC / React-Vite SPA / Kubernetes) for the **pmc-epmmformquerygui** project. It was extracted from the reference doc's embedded code blocks in Task 1 of `docs/superpowers/plans/2026-07-04-keycloak-backend-hardening.md`; `backend/` — not the markdown — is now the source of truth for code changes.

Documentation responsibilities are split across these docs:
- `pmc-epmmformquerygui-COMPLETE.md` (repo root) — the narrative/teaching reference document: auth-flow diagrams, setup steps, gotchas, and (§17) the full "when does the user see the login form again?" matrix. Read it to understand *why* the code is shaped this way.
- `docs/auth-workflow.md` — the auth-flow walkthrough traced from the current `backend/` code: first login, token refresh, silent re-auth, the "when does the login form appear?" matrix, DestinationRule `useSourceIp` vs `httpCookie`, and the BFF rationale. Supersedes the old root-level `spring_first_login_workflow.md` / `spring_silent_auth_workflow.md` (deleted).
- `docs/oauth2-migration-intro.md` — team-facing intro in Traditional Chinese (deliberately; all other docs are English): OAuth2/Keycloak basics, SPA-vs-BFF trade-offs, and the Java 8 Keycloak-adapter → Java 17 Spring Security `oauth2Login` migration story with Mermaid sequence flows.
- `docs/keycloak-realm-checklist.md` — the concrete realm/client setting values for the production Keycloak realm.
- `docs/istio-stickiness.md` — the Istio mesh dependency that multi-pod correctness relies on (see "Critical constraints" below).
- `docs/observability.md` — the management port (8081, internal only), what actuator serves there and with what auth, the `application`/`track` metric tags, Istio metrics merging, the canary-vs-stable PromQL, and the two-step management-port rollout order.
- `docs/critical-constraints.md` — the full rationale and failure mode behind every one-line rule in "Critical constraints" below. Read the matching entry before changing code a rule names.
- `backend/CLAUDE.md` — Maven/test-harness gotchas (offline builds, shared test contexts, the OneDrive `target/` workaround).

## Commands

- Run locally: `mvn spring-boot:run` (from `backend/`; needs env vars `KEYCLOAK_CLIENT_ID`, `KEYCLOAK_CLIENT_SECRET`, `KEYCLOAK_ISSUER_URI`; optional `DOWNSTREAM_API_URL`, `THIRD_PARTY_API_URL`)
- Test: `mvn -B test` (from `backend/`)
- Build: `mvn -B clean package -DskipTests -P !local-build-dir` (from `backend/`; the profile flag keeps the jar in `backend/target/` even when `EPMM_BUILD_DIR` is set, because the Dockerfile COPYs it from there), then `docker build -f Dockerfile -t <registry>/pmc-epmmformquerygui:${TAG} .` from repo root. The Dockerfile is now extracted at the repo root; its stage 1 builds from `frontend/` in the build context, which is NOT in this repo — check the SPA source out there (or drop a pre-built bundle in) before building.
- CVE gate: `node scripts/osv-scan.mjs` (from repo root; network required; exit 1 = CRITICAL found or an unrated (UNKNOWN) advisory — fails closed, exit 2 = Maven/OSV unreachable — never treat 2 as clean). `--fail-on=high` tightens it, `--offline` only makes Maven offline. Sends only public Maven coordinates to OSV.dev. `mvn -P security-scan verify` is the heavier alternative but needs an NVD API key. Its exit-code contract is tested offline by `node --test scripts/osv-scan.test.mjs`.
- Guardrail: `.githooks/pre-commit` (enable per clone: `git config core.hooksPath .githooks`) runs `mvn -o -B -q test` when `backend/` is staged, the CVE gate when `backend/pom.xml` is, the osv-scan contract tests when `scripts/osv-scan*` is, `DockerfileInjectionPathTest` when only `Dockerfile` is, and the story.js tests when `ralph/story*` is. It checks the working tree, so stage everything you changed. Never `--no-verify` a commit that touches those paths.
- Frontend must be built by Vite with `base: '/gui_epmmFormQuery/web/'`; the Dockerfile injects the SPA bundle into the pre-built jar ("jar surgery"), normalizing any build output folder to `dist` and then landing it at `PROJECT_NAME/STATIC_DIR` inside the jar. **That destination must equal `app.frontend.classpath-base` (`gui_epmmFormQuery/web`)** — one setting written in two files, and a mismatch 404s every page while health checks stay green. `DockerfileInjectionPathTest` fails the build when they drift. The runtime stage mirrors the track-a Deployments and the same test pins it: no baked-in `SPRING_CONFIG_LOCATION` (the Deployment owns it, replace semantics), `USER 1000:1000` (= runAsUser/fsGroup; never `useradd -u 1000`, the Ubuntu base already has UID 1000), `EXPOSE 8080 8081` (app + management).

**Toolchain note:** Java and Maven are portable installs under `C:\Users\leo01\tools\` (JDK 17, Maven 3.9.x). The user-level `JAVA_HOME`/`Path` environment variables already point there, so a normal shell should find `java`/`mvn` without extra steps. `.superpowers/sdd/env.ps1` (and `env.sh`) are session-scratch fallbacks written for earlier task sessions where those user-level vars weren't picked up — only source one of them if `java -version` / `mvn -v` come back not-found.

## Architecture (big picture)

Spring Boot app that hosts a React SPA under `/gui_epmmFormQuery/web/`, authenticates via server-side `oauth2Login` against Keycloak, and keeps users logged in without prompts.

**Deliberate design choice:** `server.servlet.context-path` is NOT set. Every URL carries the `/gui_epmmFormQuery` prefix explicitly, built from `app.context-prefix`. That is why `oauth2Login` sets explicit `authorizationEndpoint.baseUri` and `redirectionEndpoint.baseUri`. Do not "simplify" by introducing a context-path.

**Equally load-bearing:** `server.forward-headers-strategy: framework` in `application.yml`. TLS terminates upstream in the Istio mesh, so without it Tomcat sees plain HTTP — `{baseUrl}` in the redirect-uri resolves to `http://…` (exact-match failure at Keycloak), `isSecure()` is false, and HSTS is never emitted. Do not remove it (review finding F3a). Boot 4.2 deprecates the key (removal in 4.4) for `server.request.header.forwarded.strategy`, and the two are **mutually exclusive** (both set = startup failure). Rename it in `application.yml` and every dev/k8s ConfigMap in one change (PRD K-10), never one side alone.

**Three token-refresh layers share one `OAuth2AuthorizedClientManager`** (config in `TokenRefreshConfig`):
1. Proactive — `TokenRefreshFilter` on each authenticated request
2. Reactive — refresh when a WebClient call needs the token
3. Scheduled — `ScheduledTokenRefreshTask` (~60s) warms idle users' tokens (iterates `SessionRegistry` principals)

Token storage is a **principal-keyed `InMemoryOAuth2AuthorizedClientService`** (not Spring's default session-scoped repository) so the scheduler and multiple tabs share one token set. The principal key is the **OIDC `sub`** (`user-name-attribute: sub` — review F15): OIDC forbids relying on `preferred_username` stability, so don't change the keying back; `UserInfoService` exposes `preferred_username` as the business/display username. In-memory means pod restart = silent re-auth; multi-pod correctness depends on Istio stickiness (see "Critical constraints" below), not on this service becoming distributed.

**Silent re-authentication** (servlet session dead, Keycloak SSO alive): `LoginSuccessHandler` sets an `ea_login_hint` cookie; `SilentAuthRequestResolver` sees it and adds `prompt=none` (and applies **PKCE S256** to every authorization request via the delegate's customizer — review F1); on `login_required` failure `SilentAuthFailureHandler` MUST clear the cookie (this is the infinite-redirect-loop guard) and retries interactively. `KeycloakLogoutSuccessHandler` (extends Spring's `OidcClientInitiatedLogoutSuccessHandler`, so `end_session` correctly carries `id_token_hint` + `client_id`) clears the cookie and redirects to Keycloak's `end_session` endpoint.

**Outgoing calls:** two `WebClient` beans (`downstreamWebClient`, `thirdPartyWebClient`) — always inject with `@Qualifier`. They attach `Authorization: Bearer` automatically via the shared manager; never set the Authorization header manually (bypasses refresh, causes sporadic 401s).

**`UserInfoService`** reads claims from the already-validated `OidcUser` in the SecurityContext — no extra HTTP call to Keycloak. Roles come from authorities (stripped of `ROLE_`) plus Keycloak's `realm_access.roles` claim. The `UserInfo` record carries only claims (username, subject, email, fullName, givenName, familyName, roles) — it has no access-token field, so serializing it to the SPA can never leak a bearer token.

## Critical constraints

One line per rule. The full reasoning and failure mode of each is in `docs/critical-constraints.md`: read it before changing anything a rule names. A new invariant gets a guard test, one line here and its rationale there, all in the same commit.

- **Istio `consistentHash.httpCookie epmm-affinity` (ttl 28800s ≥ 8h session) is what makes in-memory sessions/tokens safe across pods.** Never weaken it without the DB-externalization design (spec App. A). The affinity and session cookies never share a name. Guarded by dev/k8s `validate.sh` [13].
- **Server-side `oauth2Login` only.** If the SPA adopts keycloak-js, convert to a resource server; never mix the two models.
- **One `oauth2Login` success handler (`LoginSuccessHandler`) issues the canary cookie.** A second one silently kills silent re-auth. `CanaryEvictionFilter` passes unauthenticated requests through. The roster is keyed on `preferred_username` (`CanaryUsernames`), never `getName()`. Canary stays `replicas: 1`. Both tracks run `APP_CANARY_ENABLED=true` and the roster is the live switch; wind down = empty roster → wait ≥ 90 s → canary switch off → roll back, never `replicas: 0`. Guards: `LoginSuccessHandlerCanaryTest`, `CanaryEvictionFilterTest`, `CanaryTrackDeciderTest#rosterRemovalConvergesWithinTwoHops`, `StableLiveSessionNoSwitchTest`.
- **The three canary exits log `canary EVICT_TO_STABLE: redirecting to … (user=…, cause=…)`, and only exits log** (the one entry line is `SWITCH_TO_CANARY`). The cause rule lives only in `CanaryTrackDecider.evictionCause()`. Guards: `CanaryEvictionFilterTest`, `LoginSuccessHandlerCanaryTest`.
- **`app.canary.leave-path` is one property read in three places** (controller mapping, `SecurityConfig` permitAll, `CanaryEvictionFilter` pass-through). It stays permitAll and idempotent, and clears via `CanaryCookies.clear()` only. An unset `cookie-path` falls back to `app.context-prefix`, never a `/` that ignores the prefix (an empty prefix, i.e. a root deployment, means `/`). Guards: `CanaryLeaveControllerTest`, `CanaryCookiePathTest`.
- **Root-path deployment (`app.context-prefix: ""`) is supported.** Every app cookie Path goes through `ContextPrefix.cookiePath()` (empty → explicit `/`, never a missing Path), and the OAuth `redirect-uri` is built from `${app.context-prefix}`, never a literal prefix. With the SPA at the root, the backend namespaces `/rs` `/actuator` `/oauth2` `/login` `/logout` `/page` `/canary` `/error` 404 when unmapped instead of falling back to index.html (`WebAppConfig.BACKEND_NAMESPACES`), so React routes must not use those names. Guard: `RootPathDeploymentTest` (incl. a check on the shipped yml, which the test profile overrides).
- **`/web/**` cache headers and validator are set in `WebAppConfig` only:** `noCache()` plus content ETag, with `setUseLastModified(false)`, always together. A header filter needs `setCacheControl` removed. Guard: `StaticAssetCachingTest`.
- **The SPA fallback is the dot rule (`looksLikeFile()`), never an extension allow-list.** Guard: `SpaFallbackTest`.
- **`FrontendBundleCheck` logs a missing bundle and never fails startup.** The Dockerfile injection path equals `app.frontend.classpath-base`. Guards: `FrontendBundlePresenceTest`, `DockerfileInjectionPathTest`.
- **`HttpSessionRequestCache` stays a `@Bean`** (shared by the filter chain and `LoginSuccessHandler`). Inlining it fails startup.
- **`ExternalPageController` is Fortify-hardened:** allow-listed names only, constant filenames, reads confined to `baseDir`, and request data never reaches a path or the body. Mapping is `${app.context-prefix}/page`. Guards: `ExternalPageRoutingTest`, `RequiredRoleAccessTest`.
- **CSRF: `CookieCsrfTokenRepository` with ONE cookie customizer** (`httpOnly(false).sameSite("Lax")` plus a prefix path). A second customizer re-enables HttpOnly. Guard: `CsrfConfigTest`.
- **Unauthenticated `/rs/**` → 401, everything else → 302**, via the explicit `AnyRequestMatcher` fallback (F2). Guard: `SecuritySmokeTest`.
- **Keycloak:** SSO Session Idle ≥ the 8 h servlet timeout (use 10 h), and Revoke Refresh Token OFF. See `docs/keycloak-realm-checklist.md`.
- **Only `invalid_grant` ends a login** (F10): it removes the client and expires the sessions. Any other error retries and keeps both. Guards: `ScheduledTokenRefreshTaskTest`, `TokenRefreshFilterTest`.
- **`PathPatternRequestMatcher` only.** `AntPathRequestMatcher` is removed in Security 7.
- **Session cookie `__Host-JSESSIONID`, SameSite lax** (F8/D3). Plain-HTTP local dev overrides the name.
- **No CORS config** (F4): the SPA is same-origin. Never use a wildcard with credentials.
- **`server.forward-headers-strategy: framework` is load-bearing** (F3a: https `{baseUrl}`, HSTS). Rename it to `server.request.header.forwarded.strategy` in the yml and every ConfigMap in ONE change (K-10); the two keys are mutually exclusive. Guard: `ForwardedHeadersTest`.
- **Actuator is on management port 8081 behind its own port-matched `managementSecurityFilterChain`** (`HIGHEST_PRECEDENCE`, bound `local.management.port`). It is internal-only, with no Service port or route, and is never merged into the main chain. Rollout: image first, then ConfigMap port, base-path and probes in one apply (`docs/observability.md`). Guards: `ManagementPortTest`, `ActuatorOffAppPortTest`.
- **Probe paths are permitAll in both forms (prefixed and unprefixed), health only, sessionless.** Never `/actuator/**`. Guard: `ProbeEndpointAccessTest`.
- **Feature toggles:** `app.token-refresh.enabled`, `app.silent-auth.enabled`, `app.privilege.enabled` (fails closed, 503; F17), `app.security.required-role`. Guard: `PrivilegeCheckFilterTest`.
- **Open review items:** F18 (third-party token audience) and the 2026-07-09 report's Appendix A ops confirmations.
