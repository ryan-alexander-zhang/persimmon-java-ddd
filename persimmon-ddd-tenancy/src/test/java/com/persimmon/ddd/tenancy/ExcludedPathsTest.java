package com.persimmon.ddd.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** Which paths the filter leaves without a tenant: the same ones as before its patterns moved to PathPatternParser. */
class ExcludedPathsTest {
  static final TenantResolutionFilter FILTER = new TenantResolutionFilter(request -> Optional.empty(),
      TenancyProperties.MissingTenant.REJECT, List.of("/actuator/**", "/public/*/docs", "/files/{id}", "/status"));

  static boolean excluded(String path) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
    return FILTER.shouldNotFilter(request);
  }

  static boolean excludedUnder(String contextPath, String path) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", contextPath + path);
    request.setContextPath(contextPath);
    return FILTER.shouldNotFilter(request);
  }

  @Test
  void theListedPatternsMatchAsBefore() {
    assertThat(excluded("/actuator")).isTrue();
    assertThat(excluded("/actuator/health")).isTrue();
    assertThat(excluded("/actuator/health/liveness")).isTrue();
    assertThat(excluded("/public/a/docs")).isTrue();
    assertThat(excluded("/files/7")).isTrue();
    assertThat(excluded("/status")).isTrue();
    assertThat(excludedUnder("/app", "/actuator/health")).isTrue();
  }

  @Test
  void otherPathsAreFilteredAsBefore() {
    assertThat(excluded("/actuatorx")).isFalse();
    assertThat(excluded("/notes")).isFalse();
    assertThat(excluded("/public/a/b/docs")).isFalse();
    assertThat(excluded("/files/7/raw")).isFalse();
    assertThat(excluded("/status/more")).isFalse();
    assertThat(excluded("/app/actuator/health")).isFalse();
  }

  @Test
  void aPatternPathPatternParserRefusesStopsTheStart() {
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> new TenantResolutionFilter(request -> Optional.empty(),
            TenancyProperties.MissingTenant.REJECT, List.of("/api/**/health")))
        .isInstanceOf(org.springframework.web.util.pattern.PatternParseException.class);
  }

  @Test
  void aPathThatCouldBypassIsNeverExcluded() {
    assertThat(excluded("/actuator;/health")).isFalse();
    assertThat(excluded("/actuator/../notes")).isFalse();
    assertThat(excluded("/actuator%2fhealth")).isFalse();
    assertThat(excluded("/actuator%5Chealth")).isFalse();
  }
}
