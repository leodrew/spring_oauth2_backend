# PRD: BFF fit for the k8s track-a canary deployment

## 1. Introduction / Overview

The k8s repo (`dev/k8s`, branch `ralph/go-live-blockers`, track-a) defines how this BFF is
deployed as a canary: two Deployments (`stable` ×2, `canary` ×1), an Istio VirtualService that
sends requests carrying the cookie `canary=always` under `/gui_epmmFormQuery` to the canary
subset, a hot-reloaded pilot roster ConfigMap, and per-track ConfigMaps that **replace** the
jar's `application.yml` (`SPRING_CONFIG_LOCATION`).

A review on 2026-11-29 checked BFF HEAD (`ralph/canary-static-assets`, 7745b8d) against that
contract (`dev/k8s/canary-manual/CANARY-COMPLETE.md` §0, §3.1–3.9, App. C, §6.5). The committee
gate **failed 0/3** (`mvn -B test` 129/129 green, k8s `validate.sh` 167/167 green — none of the
existing checks catch the problems below):

| # | Problem | Evidence |
|---|---|---|
| B1 | Stable never issues the canary cookie, so automatic pilot routing never happens | `canary/CanaryTrackDecider.java:51-53` returns NONE when `enabled=false`; the stable Deployment does not set `APP_CANARY_ENABLED` |
| B2 | Health probes can never fail, and every probe creates an orphan 8h session | ConfigMap sets `management.endpoints.web.base-path: /gui_epmmFormQuery/actuator`; `config/SecurityConfig.java:172-173` permits only unprefixed `/actuator/health(/**)` → 302 → kubelet counts 3xx as success |
| B3 | Logged-out / access-denied pages 404 | `web/ExternalPageController.java:37` is `@RequestMapping("/page")`, but every link uses `/gui_epmmFormQuery/page/**` |
| B4 | Login-time canary log line breaks the shared log contract | `canary/CanarySwitch.java:75` logs `canary {}: redirecting to {}` with no `user=` / `cause=` |
| I1 | Dockerfile defaults contradict the manifests | `Dockerfile:120` `ENV SPRING_CONFIG_LOCATION=file:/config/application.yaml`; `USER 1001` vs `runAsUser: 1000`; `EXPOSE 8124` unused |
| N1 | Dead / trap configuration | `/rs/gui/ping` is permitAll with no controller; `CanaryProperties.cookiePath` defaults to `"/"`; `docs/istio-stickiness.md` describes `useSourceIp` as current |

This PRD fixes the BFF side. Changes that live in `dev/k8s` are listed in §10 (Cross-repo
dependencies) and are implemented there, not by these stories.

**Decisions already taken (2026-11-29):**
- Cookie issuance: stable runs with the canary master switch **permanently on**; the hot-reloaded
  pilot roster alone decides who is switched. No stable restart per pilot.
- **No back-off cookie.** The stable↔canary bounce after a roster removal is bounded (≤ 2 extra
  hops, because the switch runs only at login and the canary session is still alive) and is
  handled by operating order instead (§7).
- The traceId log pattern must be restored in the deployed config (cross-repo, §10 K-3).

## 2. Goals

- A rostered user who logs in on stable is automatically sent to canary (CANARY-COMPLETE §6.5 rows 2–5 pass).
- Startup / readiness / liveness probes return the real health status (200 or 503) — never 302 —
  and create no HttpSession.
- `/gui_epmmFormQuery/page/logged-out` and `/gui_epmmFormQuery/page/access-denied` render.
- All three canary exits log one shape: `canary EVICT_TO_STABLE: redirecting to <path> (user=<u>, cause=<c>)`.
- The container image's defaults agree with the track-a manifests.
- Prometheus can scrape every pod on an internal management port (8081), with a `track` tag so canary and stable can be compared. Actuator is no longer served on the user-facing port.
- `mvn -B test` stays green and grows past 129 tests; a committee re-vote passes.

## 3. User Stories

Typecheck equivalent for every story: `mvn -B test-compile`; tests: `mvn -B test` (both from `backend/`).

**CVE rule (added 2026-11-29):** shipped dependencies must have **no CRITICAL CVE**. Every story that touches `backend/pom.xml` must end with `node scripts/osv-scan.mjs` exiting 0.

**Execution order:** US-011 and US-012 run **first**, before US-001. Their IDs were appended so that existing cross-references (US-001, US-006, US-009) stay valid.

**Scan of the current tree on 2026-11-29** (82 runtime jars against OSV.dev): **9 CRITICAL / 11 HIGH / 16 MODERATE**.

| Component | CRITICAL | Fixed in | Why that rules out a 3.5.x fix |
|---|---|---|---|
| Spring Framework 6.2.19 | CVE-2026-47884, CVE-2026-47890, CVE-2026-47892 | 7.0.9 only | No 6.2.x OSS fix exists |
| Tomcat 10.1.55 | CVE-2026-65905, CVE-2026-65637, CVE-2026-65182, CVE-2026-68525, CVE-2026-55276 | — | — |
| Netty 4.1.135 | CVE-2026-75595 | — | — |

Spring Boot 3.5 reached OSS end of life on 2026-06-30, and 3.5.16 is its final release, so no further 3.5.x patch will come. The Boot 4.2.0 BOM (Spring Framework 7.1.0 / Spring Security 7.2.0 / Tomcat 11.0.27 / Netty 4.2.20 / Jackson 3.1.8 + 2.21.8) returned **0 OSV findings** for its core artifacts on the same day.

### US-011: Add a no-API-key CVE gate script (OSV.dev)
**Description:** As a maintainer, I want one command that fails when a shipped dependency has a CRITICAL vulnerability. The existing `mvn -P security-scan verify` (OWASP dependency-check) needs an NVD API key this machine lacks, so it cannot be the gate.

**Acceptance Criteria:**
- [ ] `scripts/osv-scan.mjs` (Node 18+, no npm deps) is run from the repo root as `node scripts/osv-scan.mjs [--fail-on=critical|high] [--offline]`.
- [ ] The script collects the shipped jars with `mvn dependency:list -DincludeScope=runtime`, queries OSV `querybatch`, then fetches each advisory's severity, CVE alias and fixed versions.
- [ ] It prints a severity-sorted table plus counts per severity.
- [ ] Exit codes: **1** = a finding at or above the `--fail-on` level; **2** = network or Maven failure (never reported as clean); **0** = clean.
- [ ] Only public Maven coordinates are sent.
- [ ] The `security-scan` profile comment in `pom.xml` points to the script.
- [ ] The CLAUDE.md Commands section documents the script.
- [ ] Run against the current tree, the script is **expected to exit 1**; record its summary in `progress.txt`.

### US-012: Upgrade to Spring Boot 4.2.0 to clear all CRITICAL CVEs
**Description:** As a maintainer, I want the BFF on a supported Boot line (4.2: OSS support until 2027-12) with zero CRITICAL CVEs, and no behaviour change.

**Acceptance Criteria:**
- [ ] The parent is set to `4.2.0`. `java.version` stays **17**, which is the Boot 4 baseline (see Non-Goals for Java 25).
- [ ] Starters and test starters use the Boot 4 modular names, verified against the 4.2.0 BOM, with no deprecated starter left.
- [ ] Compile and API breaks are fixed with the minimum change: moved packages (`@AutoConfigureMockMvc` in 9 test classes), Spring Security 7 API changes, and the move to Jackson 3.
- [ ] All 129 tests pass. No test is deleted, disabled or weakened, and any assertion change is justified in `progress.txt`.
- [ ] Every Boot 4.0–4.2 **property rename** that affects keys used by the app or by the k8s ConfigMaps is recorded as a new K-row in §10. Under replace semantics, a renamed key silently falls back to its default.
- [ ] `node scripts/osv-scan.mjs` exits 0. HIGH findings are listed, and are fixed where a managed-version override to a fixed patch exists.
- [ ] The CLAUDE.md header line is updated to Boot 4.2.x / Security 7.2.x.

### US-001: Permit the prefixed health probe endpoints
**Description:** As an operator, I want the Kubernetes probes to reach the actuator health
endpoints without authentication, so that a broken pod actually fails its probes.

**Acceptance Criteria:**
- [ ] `SecurityConfig` permitAll adds `contextPrefix + "/actuator/health"` and `contextPrefix + "/actuator/health/**"`. The unprefixed entries stay (the jar's own default base-path is `/actuator`).
- [ ] No other actuator path is added to permitAll. In particular `.../actuator/mappings` and `.../actuator/info` still require authentication.
- [ ] New test `ProbeEndpointAccessTest` (`@SpringBootTest` + MockMvc) with properties `management.endpoints.web.base-path=/gui_epmmFormQuery/actuator` and `management.endpoint.health.probes.enabled=true`:
  - unauthenticated `GET /gui_epmmFormQuery/actuator/health/readiness` → 200
  - unauthenticated `GET /gui_epmmFormQuery/actuator/health/liveness` → 200
  - neither response has a `Set-Cookie` for `__Host-JSESSIONID` or `JSESSIONID`, and `request.getSession(false)` is null after the call
  - unauthenticated `GET /gui_epmmFormQuery/actuator/mappings` → not 200 (302 to the Keycloak authorization endpoint)
- [ ] The test fails when the two new permitAll entries are removed (reverse-test once, then restore).
- [ ] `mvn -B test` passes.

### US-002: Serve the external pages under the context prefix
**Description:** As a user who just logged out or was denied access, I want to see the
logged-out / access-denied page instead of a 404.

**Acceptance Criteria:**
- [ ] `ExternalPageController` mapping becomes `@RequestMapping("${app.context-prefix:/gui_epmmFormQuery}/page")` (leading `/`, full path built from `app.context-prefix`, matching the repo rule "no `server.servlet.context-path`").
- [ ] Fortify hardening unchanged: `pageName` is only a key into `ALLOWED_PAGES`, filenames are constants, reads stay confined to `baseDir`, nothing from the request is reflected.
- [ ] New test `ExternalPageRoutingTest`:
  - unauthenticated `GET /gui_epmmFormQuery/page/logged-out` → 200, `Content-Type` text/html
  - unauthenticated `GET /gui_epmmFormQuery/page/access-denied` → 200
  - `GET /page/logged-out` (unprefixed) is no longer answered by this controller (not 200)
- [ ] An authenticated user without `app.security.required-role` gets the access-denied page body (extend `RequiredRoleAccessTest`, or add a test: forwarded URL is `/gui_epmmFormQuery/page/access-denied` and that URL renders 200).
- [ ] `mvn -B test` passes.

### US-003: Make "stable always on, roster decides" the documented and tested contract
**Description:** As an operator, I want stable to switch rostered users to canary at login,
without restarting stable for each pilot, so that pilots no longer need the bookmarklet.

The decision logic in `CanaryTrackDecider` does **not** change. The fix is the stable Deployment
env (§10 K-1). This story makes the BFF's own comments, docs and tests describe and guard that contract.

**Acceptance Criteria:**
- [ ] `application.yml` canary block comment (currently "Only the canary Deployment sets this true …", lines ~66-69) is rewritten to say:
  - both Deployments set `APP_CANARY_ENABLED=true`
  - the pilot roster gates switching
  - the jar default stays `false` so a bare `java -jar` never routes anyone
  - the operating order in §7
- [ ] The `CanaryTrackDecider` and `CanaryProperties.enabled` javadoc are updated the same way. The decision table itself is unchanged.
- [ ] `LoginSuccessHandlerCanaryTest` gains `stablePodWithMasterSwitchOnSwitchesARosteredUser`. Setup: `track=stable`, `enabled=true`, user on roster, no cookie. Result: 302 to `/gui_epmmFormQuery/web/`, `Set-Cookie: canary=always` with `Path=/gui_epmmFormQuery`, `Cache-Control: no-store`, and the `ea_login_hint` cookie still set.
- [ ] `LoginSuccessHandlerCanaryTest` gains `stablePodWithMasterSwitchOnAndEmptyRosterSwitchesNobody`.
- [ ] `CanaryTrackDeciderTest` gains a named scenario test `rosterRemovalConvergesWithinTwoHops`. It steps:
  1. stable (lagging roster still lists the user, no cookie) → SWITCH
  2. canary (user not on roster, cookie) → EVICT
  3. stable with no new login → the eviction filter is inert on stable and no login happens, so the user stays

  The test documents that the bounce is bounded.
- [ ] Repo-root `CLAUDE.md` canary bullet is updated. It currently says winding down is "`APP_CANARY_ENABLED=false` + rolling the image back". The new order is: empty the roster → wait ≥ 90 s → canary `APP_CANARY_ENABLED=false` → image rollback.
- [ ] `mvn -B test` passes.

### US-004: One log shape for every canary exit, including login time
**Description:** As on-call, I want `grep 'canary EVICT_TO_STABLE'` to find every eviction with
its user and cause, so that a login-time eviction is not invisible or ambiguous.

**Acceptance Criteria:**
- [ ] `CanarySwitch` logs evictions as `canary EVICT_TO_STABLE: redirecting to {entryPath} (user={username}, cause={cause})`, where `cause` is `master-switch-off` when `!props.isEnabled()` and otherwise `roster-removal`. This is the same rule as `CanaryEvictionFilter`.
- [ ] The cause rule lives in one place used by both `CanarySwitch` and `CanaryEvictionFilter`, e.g. a static helper on `CanaryTrackDecider` or the filter's existing method made package-visible. It is not copy-pasted.
- [ ] `SWITCH_TO_CANARY` logs a distinct entry line: `canary SWITCH_TO_CANARY: redirecting to {entryPath} (user={username})`. It must not start with `canary EVICT_TO_STABLE`.
- [ ] The `user=` value comes from `CanaryUsernames.of(authentication)` (preferred_username, never `getName()`/`sub`).
- [ ] `LoginSuccessHandlerCanaryTest` uses a logback `ListAppender` (same pattern as `CanaryEvictionFilterTest`) and asserts all of:
  - canary pod, roster removal at login → exactly one INFO line starting `canary EVICT_TO_STABLE: redirecting to /gui_epmmFormQuery/web/` that contains `user=` and `cause=roster-removal`
  - canary pod, master switch off at login → `cause=master-switch-off`
  - stable switch → exactly one INFO line starting `canary SWITCH_TO_CANARY:`
  - the NONE path → no canary log line
- [ ] Repo-root `CLAUDE.md` "All three canary exits log the same prefix, and only the exits log" bullet is amended to name the login-time entry line as the one deliberate non-exit log.
- [ ] `mvn -B test` passes.

### US-005: Align the Dockerfile runtime stage with the track-a manifests
**Description:** As an operator, I want the image's defaults to match the Deployments, so that a
`docker run` comparison test or a future manifest does not inherit wrong defaults.

**Acceptance Criteria:**
- [ ] Remove `ENV SPRING_CONFIG_LOCATION=file:/config/application.yaml` from stage 3. Without it the image uses the jar's classpath `application.yml`. The Deployment's `SPRING_CONFIG_LOCATION=file:/app/config/application.yml` remains the only override.
- [ ] Rewrite the `NOTE:` comment above it to say:
  - the Deployment supplies `SPRING_CONFIG_LOCATION` (replace semantics)
  - the mounted file must be complete (CANARY-COMPLETE App. C)
- [ ] Run as UID/GID 1000 to match `runAsUser: 1000` / `fsGroup: 1000`. Use `USER 1000:1000` and delete the `useradd -r -u 1001 appuser` line; do **not** `useradd -u 1000` (see §7). `app.jar` must be readable by UID 1000.
- [ ] `EXPOSE 8080 8081`: app port plus the management port from US-009. Drop `8124`, which nothing listens on.
- [ ] `DockerfileInjectionPathTest` gains assertions that parse the Dockerfile text and check:
  - stage 3 has no `ENV SPRING_CONFIG_LOCATION`
  - the last `USER` instruction is `1000` or `1000:1000`
  - `EXPOSE` lists exactly `8080` and `8081`
- [ ] The existing injection-path assertions still pass.
- [ ] `mvn -B test` passes. If Docker is available, also run `docker build` and record the result. If it is not (it was not during US-007), say so in progress notes; do not claim a build ran.

### US-006: Implement the `/rs/gui/ping` diagnostic endpoint
**Description:** As an operator, I want the documented unauthenticated ping to exist and to tell
me which track answered, so that "is path resolution working, and which pod track am I on?" is one curl.

**Acceptance Criteria:**
- [ ] New `@RestController` maps `GET ${app.context-prefix:/gui_epmmFormQuery}/rs/gui/ping` and returns 200 `application/json` `{"status":"ok","track":"<app.canary.track>"}`.
- [ ] The response has `Cache-Control: no-store`.
- [ ] The endpoint reads no request data and no session. It must not create an HttpSession: no `Set-Cookie` for the session cookie, and `getSession(false)` is null after the call.
- [ ] Test: unauthenticated GET → 200 with the body above, for `track=stable` and for `track=canary`.
- [ ] Test: the response sets no session cookie.
- [ ] The permitAll entry `contextPrefix + "/rs/gui/ping"` (already present) is what lets it through. The `/rs/**` 401 entry point does not apply.
- [ ] `mvn -B test` passes.

### US-007: Default `app.canary.cookie-path` to the context prefix
**Description:** As an operator, I want a missing `cookie-path` key to fall back to a safe value, so
that a ConfigMap edit cannot silently make the routing cookie host-wide and uncleanable.

**Acceptance Criteria:**
- [ ] `CanaryProperties.cookiePath` no longer defaults to `"/"`. An unset `cookie-path` follows `app.context-prefix`, and `/gui_epmmFormQuery` when that is unset too. *(Amended after review: a literal default goes stale when the prefix changes.)*
- [ ] Its javadoc explains why `"/"` is dangerous: `clear()` only overwrites a cookie whose name, Path and Domain all match.
- [ ] `CanaryCookiePathTest` binds without `app.canary.cookie-path` and expects the Set-Cookie Path to equal the context prefix on both issue and clear, and `/gui_epmmFormQuery` with both keys missing. *(Replaces the planned `CanaryPropertiesBindingTest#cookiePathDefaultsToTheContextPrefixWhenTheKeyIsMissing`.)*
- [ ] `mvn -B test` passes.

### US-008: Bring `docs/istio-stickiness.md` up to the current DestinationRule
**Description:** As a new team member, I want the stickiness doc to describe what is deployed, so
that I do not "fix" a working DestinationRule back to the fragile setting.

**Acceptance Criteria:**
- [ ] Remove the "Current state: useSourceIp (fragile)" text.
- [ ] The current state reads `consistentHash.httpCookie { name: epmm-affinity, ttl: 28800s }`, citing `dev/k8s/canary-manual/track-a/base/02-destinationrule.yaml`.
- [ ] The rule `ttl ≥ server.servlet.session.timeout (8h)` is stated, with a pointer to k8s validate check [13].
- [ ] It states that the session cookie must never be named `epmm-affinity` or `JSESSIONID` (prod name `__Host-JSESSIONID`).
- [ ] No other doc in this repo still calls `useSourceIp` the current state (grep `useSourceIp`; comparisons in `docs/auth-workflow.md` may stay).

### US-009: Prometheus metrics on a separate management port
**Description:** As an operator, I want Prometheus to scrape the BFF's metrics, and to compare stable and canary, without exposing actuator through the gateway or making scrapes log in.

**Design:** all actuator endpoints move to a dedicated management port **8081**, which is never routed by the VirtualService (it routes only port 8080). User traffic stays on 8080. Probes and Prometheus reach the pod directly on 8081.

**Acceptance Criteria:**
- [ ] `pom.xml` adds `io.micrometer:micrometer-registry-prometheus`, with the version managed by the Boot parent and no explicit `<version>`.
- [ ] Jar `application.yml` sets:
  - `management.server.port: 8081`
  - `management.endpoints.web.base-path: /actuator` (no context prefix: the prefix exists for gateway routing, which 8081 does not use)
  - `management.endpoints.web.exposure.include: health,info,mappings,prometheus`
  - `management.endpoint.health.probes.enabled: true`
  - `management.metrics.tags.application: pmc-epmmformquerygui`
  - `management.metrics.tags.track: ${app.canary.track}`, so every metric carries `track="stable"|"canary"`
- [ ] Security for the management port is decided in code, not assumed. Boot applies the main `springSecurityFilterChain` to the management child context as well, and the test below must confirm what actually happens. Add a dedicated `SecurityFilterChain` with `@Order` before the main chain. Its `securityMatcher` matches requests whose local port equals `management.server.port`. It must:
  - `permitAll` `/actuator/health`, `/actuator/health/**`, `/actuator/prometheus`
  - `permitAll` `/actuator/info` and `/actuator/mappings` (the port is internal-only; the network controls in K-9 are what protect it)
  - `denyAll` everything else
  - be stateless (`SessionCreationPolicy.STATELESS`), with no oauth2Login, no CSRF, no request cache
- [ ] The main chain on 8080 is unchanged apart from US-001.
- [ ] New test `ManagementPortTest`: `@SpringBootTest(webEnvironment = RANDOM_PORT)` with `management.server.port=0`, using `@LocalServerPort` / `@LocalManagementPort` and a real HTTP client. It asserts:
  - mgmt `GET /actuator/health/readiness` → 200, and `/actuator/health/liveness` → 200
  - mgmt `GET /actuator/prometheus` → 200, `Content-Type` starts with `text/plain` (or the OpenMetrics type), and the body contains `track="stable"` and `http_server_requests`
  - mgmt `GET /actuator/mappings` → 200
  - no mgmt response carries a `Set-Cookie`
  - app port `GET /actuator/prometheus` and `GET /gui_epmmFormQuery/actuator/prometheus` → not 200, because actuator is no longer served on 8080
  - app port `GET /gui_epmmFormQuery/rs/gui/ping` still → 200 (US-006), so moving actuator did not disturb the app chain
- [ ] Reverse-test: remove the management chain and confirm the test fails, i.e. scrapes are redirected or denied. Then restore it.
- [ ] US-001's prefixed permitAll entries stay. They cover deployments whose ConfigMap does not set `management.server.port` yet (rollout order, §7).
- [ ] `docs/` gains a short section, either in `docs/istio-stickiness.md` or a new `docs/observability.md`, covering the port split, the `track` tag, and an example PromQL comparing canary vs stable error rate:
  `sum by (track) (rate(http_server_requests_seconds_count{status=~"5.."}[5m])) / sum by (track) (rate(http_server_requests_seconds_count[5m]))`.
- [ ] `mvn -B test` passes.

## 4. Functional Requirements

- FR-1: Unauthenticated requests to `{context-prefix}/actuator/health` and `{context-prefix}/actuator/health/**` must reach the actuator and must not create an HttpSession.
- FR-2: No actuator endpoint other than health may become unauthenticated.
- FR-3: `{context-prefix}/page/{name}` must serve the allow-listed external pages. The unprefixed `/page/**` mapping must no longer exist.
- FR-4: With `app.canary.enabled=true` and `app.canary.track=stable`, a user on the roster who logs in without the routing cookie must get `Set-Cookie: canary=always; Path=/gui_epmmFormQuery; Max-Age=28800; Secure; SameSite=Lax` and a 302 to `app.canary.entry-path`.
- FR-5: Every eviction to stable (login-time, navigation-time, self-service) must log exactly one INFO line `canary EVICT_TO_STABLE: redirecting to <entry-path> (user=<preferred_username>, cause=<master-switch-off|roster-removal|self-service>)`.
- FR-6: A login-time switch to canary must log exactly one INFO line starting `canary SWITCH_TO_CANARY:`.
- FR-7: The image must not set `SPRING_CONFIG_LOCATION`, must run as UID 1000, and must expose exactly 8080 and 8081.
- FR-8: `GET {context-prefix}/rs/gui/ping` must return 200 `{"status":"ok","track":"<track>"}` without authentication or session creation.
- FR-9: When `app.canary.cookie-path` is absent, the routing cookie Path must equal `app.context-prefix` (`/gui_epmmFormQuery` when that is absent too), never a `/` that ignores the prefix. An empty prefix (root deployment) means Path `/`.
- FR-10: All actuator endpoints must be served on management port 8081 under `/actuator`. On 8081, health, prometheus, info and mappings answer without authentication or session creation; any other path is denied.
- FR-11: `/actuator/prometheus` must expose Micrometer metrics tagged `application="pmc-epmmformquerygui"` and `track="<app.canary.track>"`.
- FR-12: The app port 8080 must no longer serve actuator endpoints once `management.server.port` is set.

## 5. Non-Goals (Out of Scope)

- Back-off / "recently evicted" cookie (decided against; the bounce is bounded, see §7).
- Splitting `app.canary.enabled` into separate issue/drain switches.
- Spring Session / Redis / JDBC externalization of sessions or tokens (spec Appendix A).
- Any change to `CanaryTrackDecider`'s decision table or `CanaryEvictionFilter`'s navigation-only rule.
- track-b (Argo Rollouts) manifests.
- Review finding F18 (third-party token audience), CSP `report-uri`, `Referrer-Policy`.
- Making `FrontendBundleCheck` fail startup.
- Implementing anything in `dev/k8s` (see §10 — listed, not done here).
- Moving the JDK from 17 to 25 (latest LTS). Boot 4.2 supports 17, and the CVE goal does not require 25. A JDK change also needs a JDK 25 install on the build machine plus base-image changes in the Dockerfile, so it is a separate decision.
- Container OS/JRE layer CVE scanning (`eclipse-temurin:17-jre` packages). `osv-scan.mjs` covers Java dependencies only. Image scanning needs Docker plus a scanner such as Trivy or Grype, and neither is installed on this machine; it belongs in CI.

## 6. Design Considerations

- Logged-out / access-denied pages are static HTML read from `app.pages.dir`. Only the URL changes, not the content.
- The ping body exposes only the track name, which the VirtualService already exposes as `x-app-track`. Nothing user-specific.

## 7. Technical Considerations

- **Operating order replaces the back-off cookie.** With stable always on, the roster is the live switch.
  - **Start a pilot:** canary `replicas: 1` Ready → verify with ping (US-006) through the gateway with the cookie → add users to the roster.
  - **Wind down:** empty the roster → wait ≥ 90 s (kubelet sync ≤ 60 s + reload 30 s) → canary `APP_CANARY_ENABLED=false` (drains remaining cookie holders on their next navigation) → roll the canary image back.
  - **Never `replicas: 0`.** A non-empty roster with no canary endpoints strands switched users on a 503.
  - **Residual risk, accepted:** during the ≤ 90 s reload skew a removed user may take up to 2 extra hops once.
- **Probe path follows a ConfigMap key.** permitAll lists both the unprefixed path (jar default) and the prefixed path (track-a ConfigMap). If `management.endpoints.web.base-path` ever changes again, US-001's test property and permitAll must change with it. k8s validate check [7] already ties probes to the base-path.
- **Management port rollout order (US-009 / K-9).**
  1. Ship the image with US-001 + US-009 while the ConfigMap still has no `management.server.port`. Actuator stays on 8080 under the prefix, so US-001 keeps the probes honest.
  2. In one apply, add `management.server.port: 8081` / `base-path: /actuator` to the ConfigMap and move the probes to 8081 / `/actuator/...`.

  Applying only half of step 2 gives 404 probes: startup fails and the pod restarts.
- **Separate management port and Spring Security.** With a different `management.server.port`, Boot runs actuator in a child context on its own Tomcat. It also registers `springSecurityFilterChain` there, which is why US-009 needs its own port-matched chain. Without it, the main chain's `anyRequest().authenticated()` 302s Prometheus. US-009's reverse-test proves this in this codebase rather than relying on this note.
- **Probe session creation** goes away with US-001. Spring Security does not create a session for permitAll requests unless something saves a request, and only the entry point saves one.
- **UID 1000 in `eclipse-temurin:17-jre`.** Current Ubuntu-noble–based tags very likely ship a user `ubuntu` with UID 1000, so `useradd -u 1000` would fail with "UID 1000 is not unique". A numeric `USER 1000:1000` needs no passwd entry and is what `runAsUser` enforces anyway. `/app/app.jar` is created by COPY as root with mode 644 (world-readable), which is enough.
- **Replace semantics.** The deployed BFF never reads the jar's `application.yml`. US-003's and US-007's changes to jar defaults/comments do not reach production by themselves. The production values live in the ConfigMaps (§10).
- **Repo rules that must keep holding** (repo-root `CLAUDE.md`):
  - one `oauth2Login` success handler
  - `CanaryEvictionFilter` passes unauthenticated requests
  - the leave-path is read in exactly three agreeing places
  - cache headers are set only in `WebAppConfig`
  - `PathPatternRequestMatcher` only
  - no CORS config
  - `ExternalPageController` Fortify constraints

## 8. Success Metrics

- §6.5 E2E table in `CANARY-COMPLETE.md` (rows 2–5, 9) passes in the pilot environment with no bookmarklet.
- `curl -o /dev/null -w '%{http_code}' http://<pod>:8080/gui_epmmFormQuery/actuator/health/readiness` returns 200 on a healthy pod and 503 when a readiness contributor is DOWN — never 302.
- After 1 h of uptime, actuator `sessions` / heap shows no probe-created sessions (compare to before: ≈ 3 probes × 6/min × 60 per pod).
- `grep 'canary EVICT_TO_STABLE' | grep -v 'cause='` returns nothing.
- Prometheus has `up{job=~".*epmm.*"} == 1` for all 3 pods. The US-009 PromQL returns one series per `track` during a pilot.
- `mvn -B test` > 129 tests, 0 failures; a committee re-vote (`committee-vote` skill, same contract) returns PASS.

## 9. Open Questions

- ~~mappings exposure~~ Decided: keep `/actuator/mappings` exposed (still behind authentication). ~~DispatcherServlet DEBUG~~ Decided: drop it (K-4). ~~Push k8s branch~~ Done 2026-11-29 (`origin/ralph/go-live-blockers` = 03719c4).
- ~~Prometheus~~ Decided: US-009, separate management port 8081.
- ~~Scrape method~~ **Decided 2026-11-29: Istio metrics merging** (the cluster already scrapes this way). K-9 uses the `prometheus.io/*` pod annotations. Original analysis: Istio metrics merging, which is on by default. Annotate pods with `prometheus.io/scrape: "true"`, `prometheus.io/port: "8081"`, `prometheus.io/path: /actuator/prometheus`; the sidecar then serves the merged metrics on `:15020/stats/prometheus`, and pilot-agent fetches 8081 locally, so the ALLOW-only AuthorizationPolicy needs no change. **Alternative:** a PodMonitor/ServiceMonitor scraping 8081 through the sidecar, which needs an extra AuthorizationPolicy rule (`to.operation.ports: ["8081"]`, `from.source.principals: [<prometheus SA>]`). The SA name is unknown, so ask the platform team.
- VirtualService `gateways` still binds `istio-system/my-gateway` while the real gateway is in `ea-pmc`. This is still undecided in the k8s repo and is a prerequisite for any gateway-level verification of K-2.

## 10. Cross-repo dependencies (`dev/k8s`, implemented there — not by the stories above)

Every k8s manifest change needs its `scripts/validate.sh` assertion in the same commit. A ConfigMap content change also needs `config-hash` re-synced and both track ConfigMaps kept identical (check [8c]). Edit `CANARY-COMPLETE.md` before the YAML when the k8s CLAUDE.md says the doc is the source of truth.

| ID | Change | Files | Depends on |
|---|---|---|---|
| K-1 | Stable Deployment env: add `APP_CANARY_ENABLED: "true"`. Rewrite the comment at `21-deployment-canary.yaml:106-108` ("stable 維持預設 false") to the new contract and operating order (§7). Update CANARY-COMPLETE §0/§3.7 and the SOP wind-down steps. | `track-a/release/20-deployment-stable.yaml`, `21-deployment-canary.yaml`, `CANARY-COMPLETE.md` | US-003 (docs agree); safe to apply with the current image |
| K-2 | VirtualService: add a rule **before** `pilot-run` that matches `uri: { exact: /gui_epmmFormQuery/canary/leave }` and routes to subset `stable`. The escape hatch then still works when the canary pod is down (stable runs the same `CanaryLeaveController`). Update CANARY-COMPLETE §3.4 first, then validate check [12]. | `track-a/base/03-virtualservice.yaml`, `CANARY-COMPLETE.md` | none |
| K-3 | Both ConfigMaps: add `logging.pattern.console: "%d{HH:mm:ss.SSS} [%X{traceId:-}] %-5level %logger{36} - %msg%n"`. The MDC key `traceId` is filled by `RequestTracingFilter`. Re-sync `config-hash`. Add it to CANARY-COMPLETE App. C.2 (falls back to Boot's default pattern → no request correlation). | `track-a/release/10-*.yaml`, `11-*.yaml`, `CANARY-COMPLETE.md` §3.5 / App. C | none |
| K-4 | Drop `logging.level.org.springframework.web.servlet.DispatcherServlet: DEBUG` from both ConfigMaps; re-sync `config-hash`. **Keep** `mappings` in `exposure.include` (decided 2026-11-29). | same ConfigMaps | none |
| K-5 | After the image with US-001 ships: remove the "⚠ 已知缺口：這三個探針目前是假的" block (`20-deployment-stable.yaml:168-190` and the canary twin), and close CANARY-COMPLETE §3.6 / §10 #9. | Deployments, `CANARY-COMPLETE.md` | US-001 released |
| K-6 | After US-002/006/007 ship: close §10 #10 (`/page` drift) and the `rs/gui/ping` half of #13. Change App. C.2's `app.canary.cookie-path` row (unset now falls back to `app.context-prefix`, default `/gui_epmmFormQuery`; never a `"/"` that ignores the prefix, and `/` only for an empty prefix, i.e. a root deployment). Update §6.2:910 to note that the login-time exit now carries `user=`/`cause=` (US-004). | `CANARY-COMPLETE.md` | US-002/004/006/007 released |
| K-7 | After US-005 ships: update the Deployment comments that quote "image 的 Dockerfile:120 ENV SPRING_CONFIG_LOCATION=file:/config/application.yaml" (`20-deployment-stable.yaml:108`, `21-deployment-canary.yaml:88`). `runAsUser: 1000` stays. | Deployments | US-005 released |
| K-9 | Management port, after the image with US-009 ships.<br>**Both ConfigMaps:** `management.server.port: 8081`, `management.endpoints.web.base-path: /actuator`, `exposure.include: health,info,mappings,prometheus`, `management.metrics.tags.application` / `track`. Add these to CANARY-COMPLETE App. C.2 (missing port → actuator falls back onto 8080 behind login). Re-sync `config-hash`.<br>**Deployments:** add `containerPort: 8081` (`name: http-mgmt`). Move the startup / readiness / liveness probes to `port: 8081`, path `/actuator/health/{readiness,liveness}`. Update validate check [7], which ties probe paths to base-path, and add a check that the probe port equals `management.server.port`.<br>**Scraping:** prometheus annotations or a PodMonitor, see §9. Do **not** add 8081 to the Service or the VirtualService. | ConfigMaps, Deployments, `CANARY-COMPLETE.md` §3.6 / App. C, `scripts/validate.sh` | US-009 released; ConfigMap and probe changes in **one** apply, otherwise the probes 404 |
| K-8 | Bump the image tag (`your-registry/pmc-epmmformquerygui:1.2.3` placeholder) to the release containing these stories. | Deployments | all stories |
| K-10 | Boot 4.2 property rename (US-012): `server.forward-headers-strategy: framework` -> `server.request.header.forwarded.strategy: framework` in **all three** ConfigMaps (track-a stable/canary, track-b 1.2.3), in the **same** change as the BFF's `application.yml`. The old key is deprecated since 4.2.0 and removed in 4.4.0; it still works on 4.2, so this is not urgent, but it is a trap: the two keys are **mutually exclusive** (setting both fails startup), and once the old key is removed a ConfigMap still using it silently drops forwarded-header handling, so the OAuth2 redirect-uri resolves to `http://` (Keycloak rejects it) and HSTS disappears. Re-sync `config-hash`; add a validate check that exactly one of the two keys is present. Every other `server.*` / `spring.*` / `management.*` / `logging.*` key in the ConfigMaps and Deployment env was checked against the Boot 4.2.0 configuration metadata and is unchanged. | ConfigMaps, `CANARY-COMPLETE.md` App. C, `scripts/validate.sh` | Image on Boot 4.2 (US-012) released; must land before any Boot 4.4 image |
