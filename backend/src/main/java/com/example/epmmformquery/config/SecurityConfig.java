package com.example.epmmformquery.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.authority.mapping.GrantedAuthoritiesMapper;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;
import org.springframework.security.oauth2.core.user.OAuth2UserAuthority;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

import com.example.epmmformquery.canary.CanaryEvictionFilter;
import com.example.epmmformquery.canary.CanarySwitch;
import com.example.epmmformquery.security.KeycloakLogoutSuccessHandler;
import com.example.epmmformquery.security.LoginSuccessHandler;
import com.example.epmmformquery.security.PrivilegeCheckFilter;
import com.example.epmmformquery.security.RequestTracingFilter;
import com.example.epmmformquery.security.SecurityLoggingFilter;
import com.example.epmmformquery.security.SilentAuthFailureHandler;
import com.example.epmmformquery.security.SilentAuthRequestResolver;
import com.example.epmmformquery.security.SpaCsrfTokenRequestHandler;
import com.example.epmmformquery.security.TokenRefreshFilter;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Security configuration with hybrid token refresh and silent re-authentication.
 *
 * FIX (vs previous draft):
 *   HttpSessionRequestCache is now declared as a top-level @Bean. Previously
 *   it was a local variable inside securityFilterChain() but was used as an
 *   autowire parameter in loginSuccessHandler(), which made Spring fail at
 *   startup with UnsatisfiedDependencyException ("No qualifying bean of type
 *   HttpSessionRequestCache available"). The IDE warning was correct.
 *
 *   With the cache as a @Bean both consumers (the filter chain that WRITES
 *   the saved request, and the success handler that READS it on redirect)
 *   share the SAME instance — which is required for the request-replay flow
 *   to work in the first place.
 */
@Configuration
@EnableScheduling
@EnableWebSecurity
public class SecurityConfig {

    private final OAuth2AuthorizedClientRepository authorizedClientRepository;
    private final OAuth2AuthorizedClientManager authorizedClientManager;
    private final OAuth2AuthorizedClientService authorizedClientService;
    private final SilentAuthRequestResolver silentAuthRequestResolver;
    private final SilentAuthFailureHandler silentAuthFailureHandler;
    private final SessionRegistry sessionRegistry;
    private final KeycloakLogoutSuccessHandler keycloakLogoutSuccessHandler;
    private final SecurityLoggingFilter securityLoggingFilter;
    private final PrivilegeCheckFilter privilegeCheckFilter;
    private final CanaryEvictionFilter canaryEvictionFilter;
    private final CanarySwitch canarySwitch;

    @Value("${app.context-prefix:}")
    private String contextPrefix;

    @Value("${app.silent-auth.hint-cookie-name:ea_login_hint}")
    private String hintCookieName;

    @Value("${app.silent-auth.hint-cookie-max-age-seconds:2592000}")
    private int hintCookieMaxAge;

    @Value("${app.silent-auth.cookie-secure:true}")
    private boolean hintCookieSecure;

    @Value("${app.security.csp-policy:}")
    private String cspPolicy;

    @Value("${app.security.csp-report-only:true}")
    private boolean cspReportOnly;

    /** Empty = any authenticated realm user; non-empty = require ROLE_<name> (F17 interim guard). */
    @Value("${app.security.required-role:}")
    private String requiredRole;

    /**
     * The canary escape hatch, permitAll'd below. Read from the same property
     * as CanaryLeaveController's @GetMapping and CanaryEvictionFilter's
     * pass-through — if this list and that mapping ever disagree, the endpoint
     * answers a logged-out user with a redirect to Keycloak instead, which is
     * exactly the situation it exists to rescue them from.
     */
    @Value("${app.canary.leave-path:/gui_epmmFormQuery/canary/leave}")
    private String canaryLeavePath;

    public SecurityConfig(OAuth2AuthorizedClientRepository authorizedClientRepository,
                          OAuth2AuthorizedClientManager authorizedClientManager,
                          OAuth2AuthorizedClientService authorizedClientService,
                          SilentAuthRequestResolver silentAuthRequestResolver,
                          SilentAuthFailureHandler silentAuthFailureHandler,
                          SessionRegistry sessionRegistry,
                          KeycloakLogoutSuccessHandler keycloakLogoutSuccessHandler,
                          SecurityLoggingFilter securityLoggingFilter,
                          PrivilegeCheckFilter privilegeCheckFilter,
                          CanaryEvictionFilter canaryEvictionFilter,
                          CanarySwitch canarySwitch) {
        this.authorizedClientRepository = authorizedClientRepository;
        this.authorizedClientManager = authorizedClientManager;
        this.authorizedClientService = authorizedClientService;
        this.silentAuthRequestResolver = silentAuthRequestResolver;
        this.silentAuthFailureHandler = silentAuthFailureHandler;
        this.sessionRegistry = sessionRegistry;
        this.keycloakLogoutSuccessHandler = keycloakLogoutSuccessHandler;
        this.securityLoggingFilter = securityLoggingFilter;
        this.privilegeCheckFilter = privilegeCheckFilter;
        this.canaryEvictionFilter = canaryEvictionFilter;
        this.canarySwitch = canarySwitch;
    }

    /**
     * THE FIX: HttpSessionRequestCache is now a proper bean.
     *
     * Used by:
     *   - securityFilterChain() — registers it on the http builder so
     *     unauthenticated requests get their original URL saved.
     *   - loginSuccessHandler() — reads the saved URL after a successful
     *     login and redirects there.
     *
     * Both must use the SAME instance, which is exactly what a @Bean gives us.
     */
    @Bean
    public HttpSessionRequestCache httpSessionRequestCache() {
        HttpSessionRequestCache cache = new HttpSessionRequestCache();
        // null = match the saved request regardless of query parameters
        // (so /web/?foo=bar comes back as /web/?foo=bar after login)
        cache.setMatchingRequestParameterName(null);
        return cache;
    }

    /**
     * The chain for the management port (8081): probes, the Prometheus scrape
     * and mappings, all without login, without a session and without cookies.
     *
     * WHY A SECOND CHAIN AT ALL: Boot does not give the management child
     * context its own security — it registers the app's
     * {@code springSecurityFilterChain} on the management server too. Without
     * this chain every 8081 request would run through the oauth2Login chain
     * below: the scrape (which never logs in) and mappings get a 302 to
     * Keycloak, and the probes get a 200 that also sets an XSRF-TOKEN cookie
     * nobody sends back. kubelet counts 3xx as success, so a redirected probe
     * checks nothing at all.
     *
     * WHY OPENING mappings/info HERE IS ACCEPTABLE: the port is internal-only.
     * It is not in the Service and never routed by the VirtualService; only
     * the kubelet and the pod's own Istio sidecar (metrics merging) reach it.
     * Do not route 8081 through the gateway, and do not fold these rules into
     * the main chain — on 8080 mappings/info must keep requiring a login.
     *
     * WHY MATCH ON THE PORT, NOT THE PATH: the paths overlap with what the
     * main chain sees when a ConfigMap has not set management.server.port yet
     * (actuator then lives on 8080, prefixed health permitAll'd there). The
     * port is the only thing that says "this request reached the internal
     * listener". It is the BOUND port ({@code local.management.port}), so a
     * random port in tests matches too; when actuator shares the app port
     * there is no management server, the property is absent, and this chain
     * matches nothing.
     */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public SecurityFilterChain managementSecurityFilterChain(HttpSecurity http,
                                                             Environment environment) throws Exception {
        http
            .securityMatcher(request -> {
                Integer port = environment.getProperty("local.management.port", Integer.class);
                return port != null && port > 0 && request.getLocalPort() == port;
            })
            .authorizeHttpRequests(a -> a
                .requestMatchers(
                        "/actuator/health",
                        "/actuator/health/**",
                        "/actuator/prometheus",
                        "/actuator/info",
                        "/actuator/mappings"
                ).permitAll()
                .anyRequest().denyAll())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .requestCache(c -> c.disable())
            .csrf(c -> c.disable());
        return http.build();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   HttpSessionRequestCache requestCache,
                                                   TokenRefreshFilter tokenRefreshFilter) throws Exception {

        String authBaseUri     = contextPrefix + "/oauth2/authorization";
        String callbackPattern = contextPrefix + "/login/oauth2/code/*";
        String logoutUrl       = contextPrefix + "/logout";
        String deniedPageUrl   = contextPrefix + "/page/access-denied";

        http
            // No .cors(): the SPA is same-origin by design (BFF) — credentialed
            // cross-origin access was review finding F4. If a cross-origin
            // consumer ever appears, add an explicit enumerated config here.
            .requestCache(c -> c.requestCache(requestCache))

            .authorizeHttpRequests(a -> {
                a.requestMatchers(
                        "/actuator/health",
                        "/actuator/health/**",
                        // The deployed actuator lives under the prefix (no
                        // context-path, see application.yml). Without these the
                        // kubelet probe gets a 302 chain ending at Keycloak,
                        // which kubelet counts as SUCCESS — a DOWN pod would
                        // still pass. Health ONLY: mappings/info stay behind
                        // login (ProbeEndpointAccessTest guards both halves).
                        contextPrefix + "/actuator/health",
                        contextPrefix + "/actuator/health/**",
                        "/error",
                        "/favicon.ico",
                        contextPrefix + "/page/**",
                        contextPrefix + "/rs/gui/ping",
                        // Unauthenticated by design: the canary failure this
                        // rescues a user from often comes with a dead session,
                        // and a redirect to Keycloak is not an escape hatch.
                        // Nothing to protect — it reads no state and only
                        // expires a routing flag.
                        canaryLeavePath
                ).permitAll();
                if (requiredRole == null || requiredRole.isBlank()) {
                    a.anyRequest().authenticated();
                } else {
                    // F17 interim guard: "authenticated" in a shared realm means
                    // every SSO user; the role narrows it to users authorized
                    // for THIS app (realm_access.roles via the mapper below).
                    a.anyRequest().hasRole(requiredRole);
                }
            })

            // F3b: BFF keeps tokens out of the browser, but XSS in the hosted
            // SPA could still ride the session cookie — CSP is the remaining
            // control. HSTS needs F3a (forward-headers) to be emitted at all.
            .headers(h -> {
                h.httpStrictTransportSecurity(hsts -> hsts
                        .maxAgeInSeconds(31536000)
                        .includeSubDomains(true));
                if (cspPolicy != null && !cspPolicy.isBlank()) {
                    h.contentSecurityPolicy(csp -> {
                        csp.policyDirectives(cspPolicy);
                        if (cspReportOnly) {
                            csp.reportOnly();
                        }
                    });
                }
            })

            .oauth2Login(oauth2 -> oauth2
                .authorizationEndpoint(auth -> auth
                        .baseUri(authBaseUri)
                        .authorizationRequestResolver(silentAuthRequestResolver))
                .redirectionEndpoint(r -> r.baseUri(callbackPattern))
                .successHandler(loginSuccessHandler(requestCache))
                .failureHandler(silentAuthFailureHandler))

            // GET logout is a documented deviation (review D7): RP-initiated
            // logout needs a top-level navigation to follow the 302 to
            // Keycloak's end_session, which fetch() cannot do.
            .logout(l -> l
                .logoutRequestMatcher(
                        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, logoutUrl))
                .logoutSuccessHandler(keycloakLogoutSuccessHandler)
                .invalidateHttpSession(true)
                .clearAuthentication(true)
                // F16: purge the server-side tokens too — otherwise a
                // still-valid access token lingers in the JVM map and entries
                // accumulate until pod restart. Keyed by getName() = sub,
                // consistent with the store (F15).
                .addLogoutHandler((req, res, auth) -> {
                    if (auth != null) {
                        authorizedClientService.removeAuthorizedClient("keycloak", auth.getName());
                    }
                })
                .deleteCookies("__Host-JSESSIONID"))

            .csrf(csrf -> csrf
                .csrfTokenRepository(spaCsrfTokenRepository())
                .csrfTokenRequestHandler(new SpaCsrfTokenRequestHandler())
                .ignoringRequestMatchers(logoutUrl))

            .sessionManagement(s -> s
                .maximumSessions(-1)
                .sessionRegistry(sessionRegistry)
                // Sessions expired by ScheduledTokenRefreshTask (dead refresh
                // token, F10): XHRs get 401 (same contract as the entry point
                // below); page navigations re-request the same URL, which
                // re-enters the auth flow — silent while Keycloak SSO is alive.
                .expiredSessionStrategy(event -> {
                    HttpServletRequest req = event.getRequest();
                    if (req.getRequestURI().startsWith(contextPrefix + "/rs/")) {
                        event.getResponse().sendError(HttpStatus.UNAUTHORIZED.value());
                    } else {
                        String query = req.getQueryString();
                        event.getResponse().sendRedirect(
                                req.getRequestURI() + (query != null ? "?" + query : ""));
                    }
                }))

            // XHRs from the SPA must see a clean 401 when the session is gone —
            // the oauth2Login default 302-to-Keycloak is unfollowable by fetch()
            // ("CORS on 302", review F2). Browser navigations keep the redirect,
            // which is what makes silent re-auth work. The explicit any-request
            // mapping is required: once a custom mapping exists, unmatched
            // requests would otherwise fall back to the FIRST-registered entry
            // point (the 401), turning every page navigation into a 401.
            .exceptionHandling(e -> e
                .accessDeniedPage(deniedPageUrl)
                .defaultAuthenticationEntryPointFor(
                        new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                        PathPatternRequestMatcher.withDefaults().matcher(contextPrefix + "/rs/**"))
                .defaultAuthenticationEntryPointFor(
                        new LoginUrlAuthenticationEntryPoint(authBaseUri + "/keycloak"),
                        AnyRequestMatcher.INSTANCE))

            .addFilterAfter(securityLoggingFilter, SecurityContextHolderFilter.class)
            .addFilterAfter(tokenRefreshFilter,    SecurityContextHolderFilter.class)
            // Canary eviction joins THIS chain rather than a second
            // SecurityFilterChain bean: an unordered second chain would either
            // fail startup or shadow this one. It needs to sit after the
            // context holder so it can read the authentication, and it
            // deliberately passes unauthenticated requests through (see the
            // guard in CanaryEvictionFilter). Inert on stable.
            .addFilterAfter(canaryEvictionFilter,  SecurityContextHolderFilter.class)
            .addFilterBefore(privilegeCheckFilter, AuthorizationFilter.class);

        return http.build();
    }

    /**
     * XSRF-TOKEN cookie for the SPA (double-submit pattern, review F8):
     * readable by JS, scoped to the context prefix instead of host-wide
     * Path=/ (a sibling app on the same gateway host must not be able to
     * clobber it), explicit SameSite=Lax. httpOnly(false) must live in this
     * same customizer — setCookieCustomizer REPLACES the customizer that
     * CookieCsrfTokenRepository.withHttpOnlyFalse() installs, so composing
     * them separately would silently re-enable HttpOnly and break the SPA.
     */
    private CookieCsrfTokenRepository spaCsrfTokenRepository() {
        CookieCsrfTokenRepository repo = new CookieCsrfTokenRepository();
        repo.setCookiePath(ContextPrefix.cookiePath(contextPrefix));
        repo.setCookieCustomizer(c -> c.httpOnly(false).sameSite("Lax"));
        return repo;
    }

    @Bean
    public TokenRefreshFilter tokenRefreshFilter() {
        return new TokenRefreshFilter(authorizedClientManager);
    }

    /**
     * The ONLY oauth2Login success handler. It owns both the ea_login_hint
     * cookie (which is what keeps re-authentication silent) and the canary
     * track switch. Registering a second success handler would replace this
     * one and silently disable silent re-auth — see LoginSuccessHandler.
     */
    @Bean
    public LoginSuccessHandler loginSuccessHandler(HttpSessionRequestCache requestCache) {
        return new LoginSuccessHandler(
                requestCache,
                contextPrefix + "/web/",
                authorizedClientRepository,
                hintCookieName,
                hintCookieMaxAge,
                ContextPrefix.cookiePath(contextPrefix),
                hintCookieSecure,
                canarySwitch);
    }

    /**
     * Keeps the servlet container from ALSO registering CanaryEvictionFilter
     * as a plain filter.
     *
     * Spring Boot auto-registers every Filter bean at LOWEST_PRECEDENCE, which
     * would put a second copy outside the security chain. Because
     * OncePerRequestFilter marks the request as already filtered, whichever
     * copy runs first wins — and the outer one runs with an empty
     * SecurityContext, so it would pass every request through and suppress the
     * real check inside the chain. That failure is silent: the canary simply
     * stops being gated. Ordering happens to favour the in-chain copy today;
     * this makes it not depend on that.
     */
    @Bean
    public FilterRegistrationBean<CanaryEvictionFilter> canaryEvictionFilterRegistration(
            CanaryEvictionFilter filter) {
        FilterRegistrationBean<CanaryEvictionFilter> reg = new FilterRegistrationBean<>(filter);
        reg.setEnabled(false);
        return reg;
    }

    @Bean
    public FilterRegistrationBean<RequestTracingFilter> requestTracingFilter() {
        FilterRegistrationBean<RequestTracingFilter> reg = new FilterRegistrationBean<>(new RequestTracingFilter());
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return reg;
    }

    /**
     * Maps Keycloak's realm_access.roles claim to ROLE_* authorities at login
     * (picked up automatically by oauth2Login). Without this, the principal
     * only carries OIDC_USER/SCOPE_* and the app.security.required-role rule
     * could never match. UserInfoService's role extraction is unaffected —
     * it dedupes against the same claim.
     */
    @Bean
    public GrantedAuthoritiesMapper realmRolesAuthoritiesMapper() {
        return authorities -> {
            java.util.Set<GrantedAuthority> mapped = new java.util.LinkedHashSet<>(authorities);
            for (GrantedAuthority authority : authorities) {
                Object realmAccess = null;
                if (authority instanceof OidcUserAuthority oidc) {
                    realmAccess = oidc.getIdToken().getClaims().get("realm_access");
                    if (realmAccess == null && oidc.getUserInfo() != null) {
                        realmAccess = oidc.getUserInfo().getClaims().get("realm_access");
                    }
                } else if (authority instanceof OAuth2UserAuthority oauth2) {
                    realmAccess = oauth2.getAttributes().get("realm_access");
                }
                if (realmAccess instanceof java.util.Map<?, ?> map
                        && map.get("roles") instanceof java.util.Collection<?> roles) {
                    for (Object role : roles) {
                        if (role instanceof String s && !s.isBlank()) {
                            mapped.add(new SimpleGrantedAuthority("ROLE_" + s));
                        }
                    }
                }
            }
            return mapped;
        };
    }
}
