# Observability — management port, metrics, canary vs stable

Where the metrics live, how Prometheus gets them through the Istio mesh, and
how to compare the canary and stable tracks with data instead of anecdotes.
This page describes the current `backend/` code (US-009). The production
values live in the dev/k8s ConfigMaps and Deployments. Those ConfigMaps
*replace* the jar's `application.yml`, so check them, not the jar, when a
pod does not behave as described here.

## Two ports

| Port | Who reaches it | What is on it | Security |
|------|----------------|---------------|----------|
| **8080** (app) | Users, via ingress gateway → VirtualService → Service | SPA (`/gui_epmmFormQuery/web/**`), `/gui_epmmFormQuery/rs/**`, OAuth2 login/logout | Main `securityFilterChain` (oauth2Login, session, CSRF) |
| **8081** (management) | Internal only: the kubelet (probes) and the pod's own Istio sidecar (metrics merging) | Actuator under `/actuator` | `managementSecurityFilterChain` (stateless, no login, no CSRF, no cookies) |

**8081 is internal only.** It is not listed in the Service and is never
routed by the VirtualService. That is the only reason the management chain
can open `mappings` and `info` without a login. **Do not** add 8081 to the
Service, the VirtualService or the gateway.

### Endpoints on 8081 and their auth

Exposure (`management.endpoints.web.exposure.include`): `health, info, mappings, prometheus`.

| Path on 8081 | Auth | Purpose |
|--------------|------|---------|
| `/actuator/health` | permitAll | Overall health. `show-details: when-authorized`, and nobody is authenticated here, so the response is status only. |
| `/actuator/health/readiness` | permitAll | readinessProbe (and startupProbe) |
| `/actuator/health/liveness` | permitAll | livenessProbe |
| `/actuator/prometheus` | permitAll | Prometheus exposition format, scraped by the sidecar |
| `/actuator/info` | permitAll | Build info |
| `/actuator/mappings` | permitAll | Every registered route. It is internal only, which is why it may be open here. |
| anything else | **denyAll** (403) | |

All of these are **stateless**: no `HttpSession`, no saved request, no
`XSRF-TOKEN` cookie. `ManagementPortTest` checks this with real HTTP on both
ports, including "no `Set-Cookie`".

### Why a second filter chain (do not merge it)

When `management.server.port` differs from `server.port`, Boot runs actuator
in a child context on its own Tomcat. It **also registers the app's
`springSecurityFilterChain` there**. Without a dedicated chain, every 8081
request would run through the oauth2Login chain:

- `/actuator/prometheus` and `/actuator/mappings` → **302 to Keycloak**, so
  the scrape gets a login page.
- Probes → 200, but with an `XSRF-TOKEN` cookie that nobody sends back.
  kubelet also counts any 3xx as success, so a redirected probe checks
  nothing.

US-009's reverse test showed both failure modes.
`managementSecurityFilterChain` is `@Order(HIGHEST_PRECEDENCE)` and matches on
the **bound** management port (`local.management.port`), not on the path. When
actuator shares the app port (a ConfigMap without `management.server.port`),
that property is absent and the chain matches nothing. The main chain then
handles actuator, with the prefixed health paths permitAll'd (US-001), and
`mappings`/`info` still require a login on 8080.

## Metric tags: `application` and `track`

`application.yml`:

```yaml
management:
  metrics:
    tags:
      application: pmc-epmmformquerygui
      track: ${app.canary.track}     # app.canary.track: ${APP_TRACK:stable}
```

Every meter carries `application="pmc-epmmformquerygui"` and
`track="stable"|"canary"`. Both Deployments set `APP_TRACK`. If a pod reports
`track="stable"` while it is the canary, its Deployment is missing
`APP_TRACK`, and the jar default won. Because these are Micrometer common
tags, they also appear on `http_server_requests_seconds_*`, the meter for
requests served on **8080**. 8081 serves the scrape, but the numbers on it
describe user traffic on the app port.

A meter only exists after its first recorded request. A freshly started pod
has no `http_server_requests_seconds_count` series until someone hits 8080.

## How Prometheus gets the metrics: Istio metrics merging

Decided in PRD §9 (the cluster already scrapes this way). Annotate the **pod
template** of both Deployments:

```yaml
metadata:
  annotations:
    prometheus.io/scrape: "true"
    prometheus.io/port: "8081"
    prometheus.io/path: /actuator/prometheus
```

With metrics merging (on by default), the sidecar injector rewrites these
annotations so that Prometheus scrapes the **sidecar** on
`:15020/stats/prometheus`. pilot-agent fetches
`localhost:8081/actuator/prometheus` **inside the pod** and serves the app's
metrics merged with Envoy's.

Because that fetch is pod-local, it never goes through the inbound Envoy
listener. The **ALLOW-only AuthorizationPolicy** (dev/k8s
`track-a/base/06-authorizationpolicy.yaml`, which allows only the ingress
gateway principal) **needs no change**. Port 15020 is the sidecar's own
admin/merge port and is not subject to that policy either.

The alternative, a PodMonitor/ServiceMonitor scraping 8081 directly, *would*
go through the sidecar inbound. It would need an extra AuthorizationPolicy
rule (`to.operation.ports: ["8081"]`, `from.source.principals: [<prometheus
SA>]`). That rule widens the policy, so validate.sh [16] must be updated with
it. Do not take that route without the platform team's Prometheus SA name.

## Comparing canary vs stable

5xx ratio per track (the pilot sign-off query):

```promql
sum by (track) (rate(http_server_requests_seconds_count{status=~"5.."}[5m]))
  /
sum by (track) (rate(http_server_requests_seconds_count[5m]))
```

During a pilot this returns one series per `track`. Useful variations:

- Scope to this app when other apps share the Prometheus:
  add `application="pmc-epmmformquerygui"` to both selectors.
- Scrape health: `up{job=~".*epmm.*"} == 1` for every pod (2 stable + 1 canary).
- p95 latency per track (needs histogram buckets enabled; the default
  `http_server_requests` meter publishes only count/sum/max):
  `histogram_quantile(0.95, sum by (track, le) (rate(http_server_requests_seconds_bucket[5m])))`.
- Mean latency per track, which works without buckets:
  `sum by (track) (rate(http_server_requests_seconds_sum[5m])) / sum by (track) (rate(http_server_requests_seconds_count[5m]))`.

Caveat: the canary has `replicas: 1` and only the pilot roster's traffic, so
its rates are small and noisy. Compare ratios over a window long enough to
hold a meaningful number of requests (e.g. `[30m]`), not raw counts.

## Rollout order (PRD §7, K-9)

The management port is a jar change *and* a ConfigMap + Deployment change.
The order matters:

1. **Ship the image with US-001 + US-009 first**, while the ConfigMap still
   has **no** `management.server.port`. The ConfigMap replaces the jar yml, so
   actuator stays on 8080 under `/gui_epmmFormQuery/actuator`. US-001's
   prefixed-health permitAll keeps the existing 8080 probes honest, and the
   management chain matches nothing.
2. **Then, in ONE apply**, make both of these changes:
   - ConfigMap: `management.server.port: 8081` and
     `management.endpoints.web.base-path: /actuator`
   - Deployments: move the startup/readiness/liveness probes to port **8081**,
     paths `/actuator/health/readiness` and `/actuator/health/liveness`, and
     add the `prometheus.io/*` pod annotations.

**Applying only half of step 2 gives 404 probes.** If you apply only the
ConfigMap, the old 8080 prefixed paths no longer exist. If you apply only the
probes, 8081 is not listening yet, or serves a different base-path. Either
way, startup fails and the pod restarts. Per dev/k8s rules, the ConfigMap
change also needs `config-hash` re-synced, both track ConfigMaps kept
identical, and the matching `scripts/validate.sh` assertions (check [7] ties
probes to the base-path) in the same commit.

## Quick checks

```bash
# inside a pod (kubectl exec -n ea-pmc deploy/pmc-epmmformquerygui -- sh)
curl -sS -o /dev/null -w '%{http_code}\n' http://localhost:8081/actuator/health/readiness   # 200, never 302
curl -sS http://localhost:8081/actuator/prometheus | grep 'track="'                         # track tag present
curl -sS http://localhost:15020/stats/prometheus | grep http_server_requests | head        # merged by the sidecar
curl -sS -D - -o /dev/null http://localhost:8081/actuator/health | grep -i set-cookie       # nothing
```
