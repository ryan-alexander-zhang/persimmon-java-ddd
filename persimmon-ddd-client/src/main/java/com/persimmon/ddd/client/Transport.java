package com.persimmon.ddd.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import javax.net.ssl.SSLContext;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HttpsSupport;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.reactor.ssl.SSLBufferMode;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslOptions;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;

/**
 * A client's own Apache HttpClient and pool, its automatic retries off; each attempt's timeouts are set on that
 * attempt's own request context through the value {@link #attempt} binds to the thread.
 */
final class Transport implements AutoCloseable {
  private static final ThreadLocal<RequestConfig> ATTEMPT = new ThreadLocal<>();

  final HttpComponentsClientHttpRequestFactory factory;
  private final PoolingHttpClientConnectionManager pool;
  private final CloseableHttpClient http;

  Transport(String name, Settings settings, SslBundle bundle, Object meterRegistry) {
    this.pool = PoolingHttpClientConnectionManagerBuilder.create()
        .setTlsSocketStrategy(tls(bundle))
        .setMaxConnTotal(settings.maxConnections())
        .setMaxConnPerRoute(settings.maxConnections())
        .setDefaultConnectionConfig(ConnectionConfig.custom()
            .setConnectTimeout(timeout(settings.connectTimeout()))
            .setTimeToLive(TimeValue.of(settings.connectionTtl()))
            .setValidateAfterInactivity(TimeValue.ofSeconds(1))
            .build())
        .build();
    this.http = HttpClients.custom()
        .setConnectionManager(pool)
        .disableAutomaticRetries()
        .useSystemProperties() // the JVM's proxy, as Spring Boot's own client honors it
        .evictExpiredConnections()
        .evictIdleConnections(TimeValue.of(settings.idleTimeout()))
        .build();
    this.factory = new HttpComponentsClientHttpRequestFactory(http);
    factory.setHttpContextFactory((method, uri) -> {
      HttpClientContext context = HttpClientContext.create();
      RequestConfig attempt = ATTEMPT.get();
      if (attempt != null) context.setRequestConfig(attempt);
      return context;
    });
    if (meterRegistry != null) PoolMetrics.bind(pool, name, meterRegistry);
  }

  /** Runs one attempt with these timeouts on its own request context. */
  @SuppressWarnings("deprecation") // the connect timeout is per connection config too, but only the request's is per attempt
  /** The timeouts bound to this thread's attempt; null outside one. */
  static RequestConfig current() {
    return ATTEMPT.get();
  }

  static <T> T attempt(Duration connect, Duration read, Duration acquire, java.util.function.Supplier<T> exchange) {
    RequestConfig outer = ATTEMPT.get(); // a call made inside another's attempt, from an interceptor, restores it
    ATTEMPT.set(RequestConfig.custom()
        .setConnectTimeout(timeout(connect))
        .setResponseTimeout(timeout(read))
        .setConnectionRequestTimeout(timeout(acquire))
        .build());
    try {
      return exchange.get();
    } finally {
      if (outer == null) ATTEMPT.remove();
      else ATTEMPT.set(outer);
    }
  }

  private static TlsSocketStrategy tls(SslBundle bundle) {
    if (bundle == null) return DefaultClientTlsStrategy.createSystemDefault();
    SSLContext context = bundle.createSslContext();
    SslOptions options = bundle.getOptions();
    return new DefaultClientTlsStrategy(context, options.getEnabledProtocols(), options.getCiphers(),
        SSLBufferMode.STATIC, HttpsSupport.getDefaultHostnameVerifier());
  }

  private static Timeout timeout(Duration duration) {
    return Timeout.ofMilliseconds(Math.max(1, duration.toMillis()));
  }

  /** Closes the client, its pool and its evictor. */
  @Override
  public void close() {
    try {
      http.close();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Apart, so a calling service without Micrometer never loads it. */
  private static final class PoolMetrics {
    static void bind(PoolingHttpClientConnectionManager pool, String name, Object registry) {
      if (!(registry instanceof io.micrometer.core.instrument.MeterRegistry)) {
        throw new IllegalArgumentException("meterRegistry must be a Micrometer MeterRegistry, not " + registry.getClass());
      }
      new io.micrometer.core.instrument.binder.httpcomponents.hc5.PoolingHttpClientConnectionManagerMetricsBinder(
              pool, name)
          .bindTo((io.micrometer.core.instrument.MeterRegistry) registry);
    }
  }
}
