package org.studentdiscounts.catalog.security;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

public final class CatalogPermissions {
  public static final String REPORT_REVIEW = "REPORT_REVIEW";
  private static final Map<String, Set<String>> PERMISSIONS_BY_ROLE =
      Map.of(
          "MODERATOR", Set.of(REPORT_REVIEW),
          "SENIOR_MODERATOR", Set.of(REPORT_REVIEW));

  private CatalogPermissions() {}

  public static Set<String> of(Collection<String> roles) {
    Set<String> permissions = new TreeSet<>();
    roles.forEach(role -> permissions.addAll(PERMISSIONS_BY_ROLE.getOrDefault(role, Set.of())));
    return permissions;
  }

  public static JwtAuthenticationConverter converter() {
    var converter = new JwtAuthenticationConverter();
    converter.setJwtGrantedAuthoritiesConverter(CatalogPermissions::authorities);
    return converter;
  }

  private static Collection<GrantedAuthority> authorities(Jwt jwt) {
    List<String> roles = jwt.getClaimAsStringList("roles");
    return of(roles == null ? List.of() : roles).stream()
        .<GrantedAuthority>map(SimpleGrantedAuthority::new)
        .toList();
  }
}
