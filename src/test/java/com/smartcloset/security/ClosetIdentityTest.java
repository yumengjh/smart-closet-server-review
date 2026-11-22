package com.smartcloset.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;

/** A management-API signature is not a 鱼搭 account: model usage from it must not be recorded under its toString(). */
class ClosetIdentityTest {
    private record Signature(String keyId, String operator, String requestId) {}

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    private static void signIn(Object principal) {
        SecurityContextHolder.getContext().setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }

    @Test void accountLoginsKeepTheirUsername() {
        signIn("alice");
        assertThat(ClosetIdentity.accountUsername()).isEqualTo("alice");
        signIn(User.withUsername("bob").password("x").authorities("ROLE_USER").build());
        assertThat(ClosetIdentity.accountUsername()).isEqualTo("bob");
    }

    @Test void nonAccountPrincipalsHaveNoAccount() {
        signIn(new Signature("primary", "admin", "a".repeat(64)));
        assertThat(ClosetIdentity.username()).startsWith("Signature[");
        assertThat(ClosetIdentity.accountUsername()).isNull();
        SecurityContextHolder.clearContext();
        assertThat(ClosetIdentity.accountUsername()).isNull();
    }
}
