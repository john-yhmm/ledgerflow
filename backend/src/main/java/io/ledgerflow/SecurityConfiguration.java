package io.ledgerflow;

import static org.springframework.security.config.Customizer.withDefaults;

import jakarta.servlet.DispatcherType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/** Who may call what. Keep in step with docs/security/authorization-matrix.md. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OperatorProperties.class)
class SecurityConfiguration {

    private static final String OPERATOR = "OPERATOR";

    /** A webhook proves itself with its signature, which is checked by the endpoint. Passwords mean nothing here. */
    @Bean
    @Order(1)
    SecurityFilterChain webhooks(HttpSecurity http) {
        return http.securityMatcher("/webhooks/**")
                .authorizeHttpRequests(requests -> requests.requestMatchers(HttpMethod.POST, "/webhooks/{provider}")
                        .permitAll()
                        .anyRequest()
                        .denyAll())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable)
                .build();
    }

    /**
     * CSRF protection is off because there are no sessions or cookies, and every state-changing endpoint accepts only
     * {@code application/json}. A browser cannot send that to another origin without a CORS preflight, which is refused.
     */
    @Bean
    SecurityFilterChain operatorApi(HttpSecurity http) {
        return http.authorizeHttpRequests(requests -> requests.dispatcherTypeMatchers(DispatcherType.ERROR)
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health")
                        .permitAll()
                        .requestMatchers(
                                HttpMethod.GET,
                                "/actuator/prometheus",
                                "/api/v1/ledger/trial-balance",
                                "/api/v1/ledger/payment-captures/{paymentId}")
                        .hasRole(OPERATOR)
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/v1/payments",
                                "/api/v1/payments/{id}/capture-entry/correct",
                                "/api/v1/sellers",
                                "/api/v1/orders")
                        .hasRole(OPERATOR)
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/v1/payments/{id}",
                                "/api/v1/sellers/{id}",
                                "/api/v1/orders/{id}",
                                "/api/v1/orders",
                                "/api/v1/provider-events",
                                "/api/v1/outbox-events")
                        .hasRole(OPERATOR)
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/v1/provider-events/{id}/requeue",
                                "/api/v1/provider-events/{id}/accept",
                                "/api/v1/provider-events/{id}/close",
                                "/api/v1/outbox-events/{id}/requeue")
                        .hasRole(OPERATOR)
                        .anyRequest()
                        .denyAll())
                .httpBasic(withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable)
                .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService operators(OperatorProperties operator, PasswordEncoder encoder) {
        return new InMemoryUserDetailsManager(User.withUsername("operator")
                .password(encoder.encode(operator.password()))
                .roles(OPERATOR)
                .build());
    }
}
