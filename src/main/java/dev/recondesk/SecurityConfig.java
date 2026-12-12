package dev.recondesk;

import jakarta.servlet.DispatcherType;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Configuration
class SecurityConfig {
    @Bean
    PasswordEncoder encoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService reviewers(PasswordEncoder encoder, @Value("${ALEX_PASSWORD}") String alex,
            @Value("${SAM_PASSWORD}") String sam, @Value("${VIEWER_PASSWORD}") String viewer,
            @Value("${OTHER_PASSWORD}") String other) {
        var users = new InMemoryUserDetailsManager();
        add(users, encoder, "reviewer-alex", alex, "REVIEWER", "10000000-0000-4000-8000-000000000001");
        add(users, encoder, "reviewer-sam", sam, "REVIEWER", "10000000-0000-4000-8000-000000000001");
        add(users, encoder, "viewer", viewer, "VIEWER", "10000000-0000-4000-8000-000000000001");
        add(users, encoder, "reviewer-other", other, "REVIEWER", "10000000-0000-4000-8000-000000000002");
        return users;
    }

    private void add(InMemoryUserDetailsManager users, PasswordEncoder encoder, String name,
                     String password, String role, String workspace) {
        if (password.isBlank()) throw new IllegalStateException("Missing demo credential");
        users.createUser(User.withUsername(name).password(encoder.encode(password))
            .authorities("ROLE_" + role, "WORKSPACE_" + workspace).build());
    }

    @Bean
    SecurityFilterChain access(HttpSecurity http) throws Exception {
        AuthenticationEntryPoint unauthorized = (request, response, ex) -> response.setStatus(401);
        return http
            .authorizeHttpRequests(auth -> auth
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.GET, "/", "/index.html", "/*.js", "/*.css", "/*.svg",
                                 "/media/**", "/csrf").permitAll()
                .requestMatchers(HttpMethod.POST, "/reports", "/cases/**").hasRole("REVIEWER")
                .anyRequest().authenticated())
            // Browser requests use a session and CSRF token. CLI calls explicitly authenticate.
            .csrf(csrf -> csrf.ignoringRequestMatchers(request ->
                request.getHeader("Origin") == null && request.getHeader("Cookie") == null
                && request.getHeader("Authorization") != null
                && request.getHeader("Authorization").startsWith("Basic ")))
            .requestCache(cache -> cache.disable())
            .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized))
            .httpBasic(basic -> basic.authenticationEntryPoint(unauthorized))
            .formLogin(form -> form.loginPage("/").loginProcessingUrl("/login")
                .successHandler((req, res, auth) -> res.setStatus(204))
                .failureHandler((req, res, ex) -> res.setStatus(401)).permitAll())
            .logout(logout -> logout.logoutSuccessHandler((req, res, auth) -> res.setStatus(204)))
            .build();
    }
}

record Operator(String username, String role, UUID workspace) {
    static Operator current() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        String workspace = auth.getAuthorities().stream().map(a -> a.getAuthority())
            .filter(value -> value.startsWith("WORKSPACE_")).findFirst().orElseThrow();
        return new Operator(auth.getName(), auth.getAuthorities().stream()
            .anyMatch(a -> "ROLE_REVIEWER".equals(a.getAuthority())) ? "REVIEWER" : "VIEWER",
            UUID.fromString(workspace.substring("WORKSPACE_".length())));
    }
}

@RestController
class SessionController {
    @GetMapping("/me")
    Operator identity() {
        return Operator.current();
    }

    @GetMapping("/csrf")
    CsrfToken token(CsrfToken token) {
        return token;
    }
}
