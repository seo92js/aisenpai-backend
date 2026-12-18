package com.seojs.aisenpai_backend.config;

import com.seojs.aisenpai_backend.github.service.CustomOAuth2UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.beans.factory.annotation.Value;

import java.util.List;

@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {
        private final CustomOAuth2UserService customOAuth2UserService;
        private final OAuth2AuthorizedClientService authorizedClientService;

        @Value("${app.frontend-url}")
        private String frontendUrl;

        @Bean
        public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
                http
                                .cors(cors -> cors.configurationSource(corsConfigurationSource())) // CORS 적용
                                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/**", "/h2-console/**",
                                                "/oauth2/logout"))
                                // h2-console(로컬) iframe만 허용하고 외부 사이트의 iframe 삽입(클릭재킹)은 차단
                                .headers(headers -> headers.frameOptions(frameOptions -> frameOptions.sameOrigin()))
                                // API 요청은 GitHub 로그인 페이지로 302 리다이렉트하지 않고 401을 반환
                                // (XHR이 리다이렉트를 따라가면 CORS 오류로 보여 프론트에서 원인을 구분할 수 없음)
                                .exceptionHandling(exceptions -> exceptions.defaultAuthenticationEntryPointFor(
                                                new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                                                PathPatternRequestMatcher.withDefaults().matcher("/api/**")))
                                .addFilterAfter(new GitHubTokenValidationFilter(authorizedClientService),
                                                BasicAuthenticationFilter.class)
                                .authorizeHttpRequests(authorize -> authorize
                                                .requestMatchers("/api/github/status", "/oauth2/**").permitAll()
                                                .requestMatchers("/api/github/webhook/**").permitAll()
                                                // 비로그인 랜딩 페이지 방문도 집계
                                                .requestMatchers(HttpMethod.POST, "/api/analytics/pageview").permitAll()
                                                .requestMatchers("/css/**", "/js/**", "/images/**", "/static/**",
                                                                "/public/**")
                                                .permitAll()
                                                .requestMatchers("/favicon.ico", "/robots.txt").permitAll()
                                                .requestMatchers("/h2-console/**").permitAll()
                                                .anyRequest().authenticated())
                                .oauth2Login(oauth2 -> oauth2
                                                .defaultSuccessUrl(frontendUrl, true)
                                                .userInfoEndpoint(userInfo -> userInfo
                                                                .userService(customOAuth2UserService)))
                                .logout(logout -> logout
                                                .logoutUrl("/oauth2/logout")
                                                .logoutSuccessUrl(frontendUrl)
                                                .invalidateHttpSession(true)
                                                .clearAuthentication(true)
                                                .deleteCookies("JSESSIONID"));
                return http.build();
        }

        @Bean
        public CorsConfigurationSource corsConfigurationSource() {
                CorsConfiguration configuration = new CorsConfiguration();
                configuration.setAllowedOrigins(List.of(frontendUrl));
                configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "PATCH"));
                configuration.setAllowedHeaders(List.of("*"));
                configuration.setAllowCredentials(true);

                UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
                source.registerCorsConfiguration("/**", configuration);
                return source;
        }
}
