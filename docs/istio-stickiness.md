# Istio stickiness — load-bearing auth dependency

Sessions and OAuth2 tokens are in-memory PER POD. The app's DestinationRule
consistentHash policy is what makes multi-pod operation correct. Removing or
weakening it reintroduces intermittent login 401s
(authorization_request_not_found) and broken API calls.

## Current config: httpCookie `epmm-affinity`, ttl 28800s

Source of truth: `dev/k8s/canary-manual/track-a/base/02-destinationrule.yaml`
(the k8s repo, outside this one). The rule `pmc-epmmformquerygui-dr` targets
the APP's Service host and sets, at `spec.trafficPolicy` (shared by the
`stable` and `canary` subsets):

    trafficPolicy:
      loadBalancer:
        consistentHash:
          httpCookie:
            name: epmm-affinity
            ttl: 28800s    # 8h — must be >= server.servlet.session.timeout

When a request carries no `epmm-affinity` cookie, Envoy generates one (with
the ttl as its lifetime) and hashes on it from then on. The affinity identity
is the browser, not the network path, so it is immune to gateway hops,
corporate NAT and client IP changes — the failure modes of the old
`useSourceIp` setting, which hashed on whatever source IP the sidecar saw
(often the ingress gateway pod's). Do not switch back to `useSourceIp`, and do
not "simplify" to `simple: ROUND_ROBIN` (see the repo-root `CLAUDE.md`,
Critical constraints).

If the canary subset is ever given more than 1 replica, uncomment the
subset-level `trafficPolicy` block in the same file with the SAME name and
ttl: a subset-level `loadBalancer` replaces the spec-level one.

## Rule 1: ttl >= the servlet session timeout (8h)

`ttl` must be at least `server.servlet.session.timeout` (8h = 28800s in
`backend/src/main/resources/application.yml` and in every track-a ConfigMap).
The session lives only in the pod that created it; once the affinity cookie
expires the next request is re-hashed, possibly onto a pod without that
session, and a user whose session has NOT expired is silently logged out.

- Do not use `ttl: 0s`. Earlier versions of this doc recommended it, but that
  makes it a browser-session cookie with no guaranteed lifetime relative to
  the 8h servlet session.
- When you change the session timeout in a ConfigMap, change the ttl here in
  the same change.
- Enforced by `dev/k8s/scripts/validate.sh` check **[13]**, which converts both
  sides to seconds and FAILs when the DestinationRule ttl is shorter than any
  track-a ConfigMap's `server.servlet.session.timeout` (or when that timeout is
  <= 0, i.e. never expires).
- Residual risk: the ttl counts from when Envoy issued the cookie and is not
  extended by activity, so a user who works continuously for more than 8h can
  still be moved to another pod once (silent re-auth covers it when Keycloak
  SSO is alive).

## Rule 2: the affinity cookie and the session cookie never share a name

Envoy writes `epmm-affinity`; Spring writes the session cookie. Two systems
writing one cookie name makes it unpredictable which one wins, and the
symptom is "occasionally logged out", with no error anywhere.

- In every deployed (mesh) environment, the session cookie must never be named
  `epmm-affinity` or `JSESSIONID`. Its production name is
  **`__Host-JSESSIONID`** (`server.servlet.session.cookie.name`, review F8).
- `JSESSIONID` is banned too because it is Spring's fallback. If a ConfigMap
  (which replaces the jar yml) drops the `cookie.name` line, Spring silently
  goes back to `JSESSIONID`, which is exactly the name the DestinationRule used
  as its affinity cookie before it was fixed. For the same reason the
  DestinationRule must never name its affinity cookie `JSESSIONID`.
- The `SERVER_SERVLET_SESSION_COOKIE_NAME=JSESSIONID` override is for
  plain-HTTP local runs only, outside the mesh (no Envoy, no affinity cookie).
- `validate.sh` check [13] requires the affinity name to equal `epmm-affinity`
  and checks it against every track-a ConfigMap's `cookie.name` and against
  `JSESSIONID`.

## Verification

    kubectl get destinationrule -A -o yaml | grep -B4 -A8 consistentHash

Confirm the policy exists in EVERY environment, targets the APP's Service
host (a rule on the Keycloak service does not protect the app), and shows
`httpCookie` with `name: epmm-affinity` and `ttl: 28800s`. Before applying
manifests, run `dev/k8s/scripts/validate.sh` and make sure [13] passes.
