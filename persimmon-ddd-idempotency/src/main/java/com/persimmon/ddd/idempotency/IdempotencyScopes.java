package com.persimmon.ddd.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * The scope a key is claimed under, as {@link IdempotencyFilter} computes it: the principal as it is
 * when no scope header is declared, otherwise a SHA-256 over the principal and every declared header,
 * an absent one included. A service's test pins the scope of a sample request with it, so a change to
 * its scope headers, which moves every stored key that request would meet, fails a test first.
 */
public final class IdempotencyScopes {
  private IdempotencyScopes() {}

  /**
   * The scope of a request from {@code principal} carrying {@code headers} (names in any case, each
   * with its values), under the declared {@code scopeHeaders}.
   */
  public static String of(String principal, List<String> scopeHeaders, Map<String, List<String>> headers) {
    Map<String, List<String>> byName = new LinkedHashMap<>();
    headers.forEach((name, values) -> byName.put(name.toLowerCase(Locale.ROOT), values));
    return of(principal, normalized(scopeHeaders), name -> byName.getOrDefault(name, List.of()));
  }

  static String of(String principal, List<String> normalizedHeaders, Function<String, List<String>> values) {
    if (normalizedHeaders.isEmpty()) {
      return principal;
    }
    MessageDigest digest = sha256();
    byte[] bytes = principal.getBytes(StandardCharsets.UTF_8);
    digest.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
    digest.update(bytes);
    update(digest, normalizedHeaders, values);
    return HexFormat.of().formatHex(digest.digest());
  }

  /** Lowercased, deduplicated, sorted: header order and case never matter. */
  static List<String> normalized(List<String> headers) {
    return headers.stream().map(h -> h.toLowerCase(Locale.ROOT)).distinct().sorted().toList();
  }

  /** Each header as its name, its value count (0 when absent) and each value length-prefixed, so absent and empty differ. */
  static void update(MessageDigest digest, List<String> names, Function<String, List<String>> lookup) {
    for (String name : names) {
      List<String> values = lookup.apply(name);
      digest.update((name + '\n' + values.size() + '\n').getBytes(StandardCharsets.UTF_8));
      for (String value : values) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
        digest.update(bytes);
      }
    }
  }

  static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
