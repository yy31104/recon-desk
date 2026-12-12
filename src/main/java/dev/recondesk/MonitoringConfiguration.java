package dev.recondesk;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Profile("monitoring")
@EnableScheduling
class MonitoringConfiguration {
    @Bean
    @Order(1)
    SecurityFilterChain managementAccess(HttpSecurity http, Environment environment) throws Exception {
        return http
            .securityMatcher(request ->
                request.getLocalPort() == environment.getProperty("local.management.port", Integer.class, -1)
                && request.getLocalPort() != environment.getProperty("local.server.port", Integer.class, -1))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.GET, "/actuator/prometheus").permitAll()
                .anyRequest().denyAll())
            .build();
    }
}
