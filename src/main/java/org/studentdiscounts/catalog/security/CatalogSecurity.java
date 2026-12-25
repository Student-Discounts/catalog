package org.studentdiscounts.catalog.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.studentdiscounts.catalog.api.CatalogProblems;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class CatalogSecurity {
  private static final org.slf4j.Logger LOG =
      org.slf4j.LoggerFactory.getLogger(CatalogSecurity.class);
  public static final String MODERATION_PATHS = "/api/v1/catalog/moderation/**";
  private static final Set<String> READ_ONLY_METHODS = Set.of("GET", "HEAD", "OPTIONS");

  @Bean
  @Order(1)
  SecurityFilterChain moderationChain(HttpSecurity http, ObjectMapper json) throws Exception {
    AuthenticationEntryPoint unauthorized =
        (request, response, failure) -> {
          response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
          CatalogProblems.write(json, request, response, 401, "UNAUTHORIZED");
        };
    AccessDeniedHandler forbidden =
        (request, response, failure) -> {
          if (failure instanceof CsrfException) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            CatalogProblems.write(json, request, response, 401, "UNAUTHORIZED");
            return;
          }
          var authentication = SecurityContextHolder.getContext().getAuthentication();
          LOG.warn(
              "Catalog access denied; subject={} method={} path={}",
              authentication == null ? null : authentication.getName(),
              request.getMethod(),
              request.getRequestURI());
          CatalogProblems.write(json, request, response, 403, "FORBIDDEN");
        };
    return stateless(http.securityMatcher(MODERATION_PATHS))
        .authorizeHttpRequests(
            access -> access.anyRequest().hasAuthority(CatalogPermissions.REPORT_REVIEW))
        .exceptionHandling(
            errors -> errors.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
        .oauth2ResourceServer(resource ->
            resource
                .jwt(jwt -> jwt.jwtAuthenticationConverter(CatalogPermissions.converter()))
                .authenticationEntryPoint(unauthorized)
                .accessDeniedHandler(forbidden)
                .withObjectPostProcessor(
                    new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                      @Override
                      public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
                        filter.setAuthenticationFailureHandler((request, response, failure) -> {
                          if (failure instanceof AuthenticationServiceException) {
                            CatalogProblems.write(
                                json, request, response, 503, "DEPENDENCY_UNAVAILABLE");
                          } else {
                            unauthorized.commence(request, response, failure);
                          }
                        });
                        return filter;
                      }
                    }))
        .build();
  }

  @Bean
  @Order(2)
  SecurityFilterChain publicChain(HttpSecurity http) throws Exception {
    return stateless(http.securityMatcher(CatalogSecurity::isReadOnly))
        .headers(headers -> headers.cacheControl(cache -> cache.disable()))
        .authorizeHttpRequests(access -> access.anyRequest().permitAll())
        .build();
  }

  @Bean
  RequestRejectedHandler malformedRequests(ObjectMapper json) {
    return (request, response, rejected) ->
        CatalogProblems.write(json, request, response, 400, "MALFORMED_REQUEST");
  }

  private static boolean isReadOnly(HttpServletRequest request) {
    return READ_ONLY_METHODS.contains(request.getMethod());
  }

  private static HttpSecurity stateless(HttpSecurity http) throws Exception {
    return http.sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .requestCache(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .httpBasic(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable);
  }
}
