package com.example.epmmformquery.canary;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The roster is a hand-maintained list of login names, but this app sets
 * user-name-attribute: sub, so Authentication.getName() is a UUID (review
 * F15). Resolving the roster key through getName() would mean no entry ever
 * matches and every pilot user is treated as "not on the roster".
 */
class CanaryUsernamesTest {

    private OAuth2AuthenticationToken subKeyedAuth() {
        OidcIdToken idToken = new OidcIdToken("id-token",
                Instant.now(), Instant.now().plusSeconds(300),
                Map.of("sub", "6f1e6b2c-0000-4a11-9d33-abcdef123456",
                       "preferred_username", "leo"));
        // name attribute = sub, mirroring user-name-attribute: sub in yml
        DefaultOidcUser user = new DefaultOidcUser(
                List.of(new SimpleGrantedAuthority("OIDC_USER")), idToken, "sub");
        return new OAuth2AuthenticationToken(user, user.getAuthorities(), "keycloak");
    }

    @Test
    void resolvesPreferredUsernameNotTheSubject() {
        OAuth2AuthenticationToken auth = subKeyedAuth();

        // Guard the premise: getName() really is the UUID here.
        assertThat(auth.getName()).isEqualTo("6f1e6b2c-0000-4a11-9d33-abcdef123456");

        assertThat(CanaryUsernames.of(auth)).isEqualTo("leo");
    }

    @Test
    void returnsNullWhenThereIsNoAuthentication() {
        assertThat(CanaryUsernames.of(null)).isNull();
    }

    @Test
    void returnsNullForAnUnauthenticatedToken() {
        AnonymousAuthenticationToken anonymous = new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));
        anonymous.setAuthenticated(false);

        assertThat(CanaryUsernames.of(anonymous)).isNull();
    }

    @Test
    void rosterLookupMatchesTheResolvedName() {
        // The end-to-end premise of BLOCKER 2: a roster holding login names is
        // only useful if the resolver produces login names.
        CanaryProperties props = new CanaryProperties();
        CanaryPilotRoster roster = new CanaryPilotRoster(props);

        assertThat(roster.contains(CanaryUsernames.of(subKeyedAuth()))).isFalse(); // empty roster
        assertThat(CanaryUsernames.of(subKeyedAuth())).isEqualTo("leo");
    }
}
