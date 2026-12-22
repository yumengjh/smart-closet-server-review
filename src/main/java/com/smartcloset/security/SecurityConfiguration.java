package com.smartcloset.security;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
@org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
@EnableConfigurationProperties({ClosetCorsProperties.class, AccountProperties.class, ResourceLimitProperties.class})
public class SecurityConfiguration {
    @Bean CorsConfigurationSource corsConfigurationSource(ClosetCorsProperties properties) {
        var source = new UrlBasedCorsConfigurationSource();
        var internal = new CorsConfiguration();
        source.registerCorsConfiguration("/api/agent/internal/**", internal);
        var cors = new CorsConfiguration();
        cors.setAllowedOrigins(properties.allowedOrigins());
        cors.setAllowCredentials(true);
        cors.setAllowedMethods(List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("Content-Type", "X-XSRF-TOKEN", "Idempotency-Key", "X-Guest-Visitor", "X-Upload-Owner", "X-Closet-Account", AppClientGate.HEADER, "Accept"));
        cors.setExposedHeaders(List.of("Location", "Retry-After"));
        cors.setMaxAge(600L);
        source.registerCorsConfiguration("/api/**", cors);
        return source;
    }

    @Bean CookieCsrfTokenRepository csrfTokenRepository(@Value("${CLOSET_COOKIE_SECURE:#{null}}") Boolean secure) {
        var repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieCustomizer(cookie -> {
            cookie.sameSite("Lax");
            if (secure != null) cookie.secure(secure);
        });
        return repository;
    }
    /**
     * BCrypt (cost 12). Issue #155: BCrypt only reads the first 72 UTF-8 bytes, and no stored password can be longer
     * (ClosetAccountService.checkPassword), so a longer input never matches instead of matching by its prefix. The hash is
     * still computed so the answer takes the same time.
     */
    @Bean PasswordEncoder passwordEncoder() {
        var bcrypt = new BCryptPasswordEncoder(12);
        return new PasswordEncoder() {
            @Override public String encode(CharSequence raw) { return bcrypt.encode(raw); }
            @Override public boolean matches(CharSequence raw, String encoded) {
                boolean tooLong = raw != null && raw.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > ClosetAccountService.PASSWORD_MAX_BYTES;
                return bcrypt.matches(raw, encoded) && !tooLong;
            }
            @Override public boolean upgradeEncoding(String encoded) { return bcrypt.upgradeEncoding(encoded); }
        };
    }

    @Bean AuthenticationProvider closetAuthenticationProvider(org.springframework.jdbc.core.JdbcTemplate jdbc, PasswordEncoder encoder) {
        var provider = new DaoAuthenticationProvider(name -> {
            if (PresetOwner.reserved(name)) throw new org.springframework.security.core.userdetails.UsernameNotFoundException("账号或密码不正确。");
            var rows = jdbc.query("SELECT username,password_hash,role,enabled FROM closet_user WHERE username=?",
                    (r,n) -> User.withUsername(r.getString(1)).password(r.getString(2)).authorities("ROLE_" + r.getString(3)).build(), name);
            if (rows.isEmpty()) throw new org.springframework.security.core.userdetails.UsernameNotFoundException("账号或密码不正确。");
            return rows.getFirst();
        }) {
            @Override protected void additionalAuthenticationChecks(org.springframework.security.core.userdetails.UserDetails user,
                    org.springframework.security.authentication.UsernamePasswordAuthenticationToken authentication) {
                super.additionalAuthenticationChecks(user, authentication);
                var state = jdbc.queryForList("SELECT enabled,purge_at_ms,closed_by_admin FROM closet_user WHERE username=?", user.getUsername()).stream().findFirst().orElse(null);
                boolean enabled = state != null && ((Number) state.get("ENABLED")).intValue() != 0;
                Number purgeAt = state == null ? null : (Number) state.get("PURGE_AT_MS");
                // Closed by an administrator: the owner cannot undo it, so it answers like a disabled account.
                boolean mayUndo = state != null && ((Number) state.get("CLOSED_BY_ADMIN")).intValue() == 0;
                // Only after the password matched, so nobody else learns that the account exists or is closing.
                if (!enabled && mayUndo && purgeAt != null && purgeAt.longValue() > System.currentTimeMillis()) throw new AccountClosingException(user.getUsername(), purgeAt.longValue());
                if (!enabled) throw new org.springframework.security.authentication.BadCredentialsException("账号或密码不正确。");
            }
        };
        provider.setPasswordEncoder(encoder);
        return provider;
    }

    @Bean AuthenticationManager authenticationManager(AuthenticationConfiguration configuration) throws Exception { return configuration.getAuthenticationManager(); }
    @Bean SecurityContextRepository securityContextRepository() { return new HttpSessionSecurityContextRepository(); }

    @Bean SecurityFilterChain closetSecurity(HttpSecurity http, ClosetAccountService accounts,
            SecurityContextRepository contexts, PortableLoginService portableLinks, tools.jackson.databind.ObjectMapper json,
            CorsConfigurationSource corsConfigurationSource, CookieCsrfTokenRepository csrfTokenRepository, SecurityAudit audit,
            ResourceLimitProperties limits,
            @Value("${closet.account.session-absolute-lifetime:30d}") java.time.Duration absoluteLifetime,
            @Value("${closet.app.min-version:}") String appMinVersion) throws Exception {
        org.springframework.security.authorization.AuthorizationManager<org.springframework.security.web.access.intercept.RequestAuthorizationContext> passwordSettled =
                (authentication, context) -> {
                    var current = authentication.get();
                    return new org.springframework.security.authorization.AuthorizationDecision(signedIn(current) && !accounts.mustChange(current.getName()));
                };
        org.springframework.security.authorization.AuthorizationManager<org.springframework.security.web.access.intercept.RequestAuthorizationContext> adminReady =
                org.springframework.security.authorization.AuthorizationManagers.allOf(
                        org.springframework.security.authorization.AuthorityAuthorizationManager.<org.springframework.security.web.access.intercept.RequestAuthorizationContext>hasRole("ADMIN"),
                        passwordSettled);
        http
            .cors(cors -> cors.configurationSource(corsConfigurationSource))
            .headers(headers -> headers.referrerPolicy(policy -> policy.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)))
            .csrf(csrf -> csrf.csrfTokenRepository(csrfTokenRepository).ignoringRequestMatchers("/api/agent/internal/tool", "/api/agent/internal/permits"))
            .exceptionHandling(errors -> errors
                    // Issue #175: a session signed out by the per-account limit says so; nothing about the other devices.
                    .authenticationEntryPoint((request, response, error) -> {
                        if (ClosetLoginSessions.evicted(request)) writeError(response, json, 401, "SESSION_EVICTED", "该账号已在其他设备登录，本设备已退出，请重新登录。");
                        else writeError(response, json, 401, "AUTHENTICATION_REQUIRED", "登录已失效，请重新登录。");
                    })
                    .accessDeniedHandler((request, response, error) -> {
                        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
                        var account = signedIn(auth) ? accounts.find(auth.getName()) : null;
                        if (error instanceof CsrfException) { audit.csrfRejected(request, auth); writeError(response, json, 403, "CSRF_INVALID", "安全校验已失效，请刷新页面后重新提交。"); }
                        else if (account != null && account.enabled() && account.mustChangePassword())
                            writeError(response, json, 403, "PASSWORD_CHANGE_REQUIRED", "请先修改初始密码，再使用衣柜功能。");
                        else { audit.accessDenied(request, auth, null); writeError(response, json, 403, "ACCESS_DENIED", "当前账号无权执行此操作。"); }
                    }))
            .securityContext(context -> context.securityContextRepository(contexts))
            // The per-account session limit (5) is enforced by ClosetLoginSessions from the login controllers (issue #153);
            // a maximumSessions() here would only run for framework-driven logins, which this application does not use.
            .sessionManagement(session -> session.sessionFixation(fixation -> fixation.migrateSession()))
            .formLogin(form -> form.disable())
            .httpBasic(basic -> basic.disable())
            .logout(logout -> logout.disable())
            .authorizeHttpRequests(auth -> auth
                    .dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC).permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/agent/internal/tool", "/api/agent/internal/permits").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/auth/csrf").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/auth/login", "/api/auth/reactivate", "/api/auth/register").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/auth/registration").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/auth/portable-login").permitAll()
                    // Email codes and password reset (design 2026-11-24 §4.4): signed-out visitors, CSRF still applies; 404 while mail is off.
                    .requestMatchers(HttpMethod.GET, "/api/auth/email-code/challenge").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/auth/email-code", "/api/auth/password-reset").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/health", "/api/app/analytics").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/t").permitAll()
                    // Feedback (design 2026-11-23): signed-out visitors may send it, CSRF still applies; the controller decides who sent it.
                    .requestMatchers(HttpMethod.GET, "/api/feedback/options", "/api/feedback/challenge").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/feedback").permitAll()
                    // Announcements (design 2026-12-17): the login-page list, the pictures and the event report are open; the report still needs CSRF.
                    .requestMatchers(HttpMethod.GET, "/api/announcements/public", "/api/announcements/*/image", "/api/announcements/*/thumb").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/announcements/events").permitAll()
                    // Guest experience (design 2026-12-17, #322): open to signed-out visitors; POSTs still need CSRF. The controller answers 404 while it is off.
                    .requestMatchers(HttpMethod.GET, "/api/app/guest", "/api/guest/**").permitAll()
                    .requestMatchers(HttpMethod.HEAD, "/api/app/guest", "/api/guest/**").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/guest/**").permitAll()
                    // Help articles for guests: the controller answers 401 to signed-out callers while the guest experience is off.
                    .requestMatchers(HttpMethod.GET, "/api/agent/help", "/api/agent/help/**").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/public/creations/showcases", "/api/public/creations/showcases/*/image").permitAll()
                    .requestMatchers(HttpMethod.HEAD, "/api/public/creations/showcases", "/api/public/creations/showcases/*/image").permitAll()
                    // #195: the only anonymous try-on route, a short-lived random-token capability for one reference image.
                    .requestMatchers(HttpMethod.GET, "/api/tryon/reference/*/*").permitAll()
                    .requestMatchers(HttpMethod.HEAD, "/api/tryon/reference/*/*").permitAll()
                    .requestMatchers("/workflow/**", "/studio/**").access(adminReady)
                    .requestMatchers("/api/auth/**").authenticated()
                    // Role rules live on the matchers (decoded paths, same rules as MVC routing), never on raw URI strings.
                    .requestMatchers("/api/admin/**", "/api/garments", "/api/segmentations/**", "/api/segmentation-methods").access(adminReady)
                    .requestMatchers(HttpMethod.POST, "/api/workflows", "/api/recognitions", "/api/garments/*/workflows").access(adminReady)
                    .requestMatchers("/api/**").access(passwordSettled)
                    .anyRequest().permitAll());
        // Native app version gate (原生应用设计 N6): after CORS so an app's 426 is readable.
        http.addFilterAfter(new AppClientGate(appMinVersion), org.springframework.web.filter.CorsFilter.class);
        http.addFilterAfter(new org.springframework.web.filter.OncePerRequestFilter() {
            @Override protected void doFilterInternal(jakarta.servlet.http.HttpServletRequest request, HttpServletResponse response,
                    jakarta.servlet.FilterChain chain) throws jakarta.servlet.ServletException, IOException {
                var session = request.getSession(false);
                if (session != null && System.currentTimeMillis() - session.getCreationTime() >= absoluteLifetime.toMillis()) {
                    // Drop the expired session and carry on anonymously: protected routes answer 401, login still works.
                    session.invalidate(); org.springframework.security.core.context.SecurityContextHolder.clearContext();
                }
                chain.doFilter(request, response);
            }
        }, org.springframework.web.filter.CorsFilter.class);
        // An Android share sent before the service worker takes control only redirects. Do not parse its multipart body.
        var shareFallback = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/inspirations/share");
        http.addFilterBefore(new org.springframework.web.filter.OncePerRequestFilter() {
            @Override protected void doFilterInternal(jakarta.servlet.http.HttpServletRequest request, HttpServletResponse response,
                    jakarta.servlet.FilterChain chain) throws jakarta.servlet.ServletException, IOException {
                if (!shareFallback.matches(request)) {
                    chain.doFilter(request, response);
                    return;
                }
                response.setStatus(HttpServletResponse.SC_SEE_OTHER);
                response.setHeader("Location", request.getContextPath() + "/inspirations?shared=0");
            }
        }, org.springframework.security.web.csrf.CsrfFilter.class);
        // Issue #128: body ceiling before CSRF, login and controllers parse anything; after CORS so the 413 is readable cross-origin.
        http.addFilterAfter(new RequestBodyLimitFilter(limits.maxBodySize().toBytes(), limits.authMaxBodySize().toBytes()),
                org.springframework.web.filter.CorsFilter.class);
        http.addFilterAfter(new PortableLoginFilter(portableLinks, audit), org.springframework.web.filter.CorsFilter.class);
        // Issue #160: runs once the session (and any portable grant) is settled, before CSRF and the route rules.
        http.addFilterAfter(new ExpectedAccountFilter(), PortableLoginFilter.class);
        return http.build();
    }

    private static boolean signedIn(org.springframework.security.core.Authentication auth) {
        return auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken);
    }
    private static void writeError(HttpServletResponse response, tools.jackson.databind.ObjectMapper json,
            int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        json.writeValue(response.getOutputStream(), Map.of("code", code, "message", message));
    }
}
