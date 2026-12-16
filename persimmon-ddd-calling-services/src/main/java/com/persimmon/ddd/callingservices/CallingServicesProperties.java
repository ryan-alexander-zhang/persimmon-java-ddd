package com.persimmon.ddd.callingservices;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The services that call this application. Every bounded context is guarded unless listed in {@code unguardedContexts};
 * no setting left out opens one.
 *
 * @param services each calling service by name
 * @param unguardedContexts contexts any call reaches without a credential, by the names ContextNames gives
 * @param exemptPaths Spring MVC path patterns (without the context path) with an authentication of their own
 * @param actingHeaders the headers a calling service names the user it acts for in, carried to the handler as given
 * @param filterOrder the filter's order; before persimmon-ddd-idempotency's (-90), so a refused call claims no key
 */
@ConfigurationProperties("persimmon.ddd.calling-services")
public record CallingServicesProperties(
    @DefaultValue Map<String, Service> services,
    @DefaultValue List<String> unguardedContexts,
    @DefaultValue List<String> exemptPaths,
    @DefaultValue List<String> actingHeaders,
    @DefaultValue("-100") int filterOrder) {

  /** Every guarded context, in {@link Service#contexts()}; never the default. */
  public static final String EVERY_CONTEXT = "*";

  /**
   * @param credential the service's own credential, from the deployment's secrets; unset or blank matches no call
   * @param contexts the guarded contexts it may call, or {@value #EVERY_CONTEXT}; none listed, none
   */
  public record Service(String credential, @DefaultValue List<String> contexts) {}
}
