package org.studentdiscounts.catalog.security;

import java.util.Collection;
import java.util.Objects;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;

@Configuration(proxyBeanMethods = false)
public class AccessTokenValidators {
  @Bean
  OAuth2TokenValidator<Jwt> expirationRequired() {
    return new JwtClaimValidator<>(JwtClaimNames.EXP, Objects::nonNull);
  }

  @Bean
  OAuth2TokenValidator<Jwt> subjectIsUuid() {
    return new JwtClaimValidator<Object>(JwtClaimNames.SUB, AccessTokenValidators::canonicalUuid);
  }

  @Bean
  OAuth2TokenValidator<Jwt> sessionIsUuid() {
    return new JwtClaimValidator<Object>("sid", AccessTokenValidators::canonicalUuid);
  }

  @Bean
  OAuth2TokenValidator<Jwt> rolesAreStrings() {
    return new JwtClaimValidator<Object>(
        "roles",
        value ->
            value instanceof Collection<?> roles
                && roles.stream().allMatch(String.class::isInstance));
  }

  static boolean canonicalUuid(Object value) {
    if (!(value instanceof String text)) return false;
    try {
      return UUID.fromString(text).toString().equalsIgnoreCase(text);
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }
}
