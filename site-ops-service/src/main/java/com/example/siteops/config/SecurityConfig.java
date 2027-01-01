package com.example.siteops.config;

import com.example.siteops.channel.WahaWebhookController;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Default-deny. Reachable: the actuator trio the platform scrapes, and the
 * messaging gateway's webhook, which authenticates each call by its signature.
 * Every other path is refused until an endpoint is added together with its own
 * authentication rule.
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain siteOpsSecurity(HttpSecurity http) throws Exception {
        http.csrf(csrf -> csrf.disable())
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(EndpointRequest.to("health", "info", "prometheus")).permitAll()
                        // Not anonymous: the controller refuses every call that is not
                        // signed with the gateway's shared key.
                        .requestMatchers(HttpMethod.POST, WahaWebhookController.PATH).permitAll()
                        .anyRequest().denyAll());
        return http.build();
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
