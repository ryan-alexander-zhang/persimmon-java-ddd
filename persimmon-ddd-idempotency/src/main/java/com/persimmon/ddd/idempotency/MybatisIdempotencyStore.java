package com.persimmon.ddd.idempotency;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;

/** The primary key is the lock: whoever inserts first owns the claim. */
public class MybatisIdempotencyStore implements IdempotencyStore {
  private static final Logger log = LoggerFactory.getLogger(MybatisIdempotencyStore.class);
  private static final TypeReference<Map<String, String>> HEADERS = new TypeReference<>() {};

  private final IdempotencyMapper mapper;
  private final JsonMapper json;
  private final Clock clock;

  public MybatisIdempotencyStore(IdempotencyMapper mapper, JsonMapper json, Clock clock) {
    this.mapper = mapper;
    this.json = json;
    this.clock = clock;
  }

  @Override
  public Claim claim(Key key, String fingerprint, Duration lease, String token, boolean retakeExpiredPending) {
    Objects.requireNonNull(token, "claim token");
    Instant now = clock.instant();
    mapper.delete(where(key).eq("state", "COMPLETE").le("expires_at", now));
    IdempotencyRecord row = new IdempotencyRecord();
    row.setTenantId(key.tenant());
    row.setPrincipal(key.principal());
    row.setIdempotencyKey(key.value());
    row.setClaimToken(token);
    row.setFingerprint(fingerprint);
    row.setState("PENDING");
    row.setCreatedAt(now);
    row.setExpiresAt(now.plus(lease));
    try {
      mapper.insert(row);
      return new Claim.Won(row.getClaimToken());
    } catch (DuplicateKeyException taken) {
      IdempotencyRecord existing = mapper.selectOne(where(key));
      if (existing == null) {
        return new Claim.InProgress();
      }
      if (!fingerprint.equals(existing.getFingerprint())) {
        return new Claim.Mismatch();
      }
      if (!"COMPLETE".equals(existing.getState())) {
        if (existing.getExpiresAt().isAfter(now)) {
          return new Claim.InProgress();
        }
        if (!retakeExpiredPending || !"PENDING".equals(existing.getState())) {
          return new Claim.OutcomeUnknown();
        }
        // Past its lease and never taken: its command did not commit, so the key is freed and this call runs.
        int freed = mapper.delete(where(key).eq("claim_token", existing.getClaimToken()).eq("state", "PENDING"));
        log.info("event=idempotency_record action=retake_expired outcome={}", freed > 0 ? "freed" : "not_matched");
        try {
          mapper.insert(row);
          return new Claim.Won(row.getClaimToken());
        } catch (DuplicateKeyException raced) {
          return new Claim.InProgress();
        }
      }
      if (!existing.getExpiresAt().isAfter(now)) {
        return new Claim.InProgress();
      }
      return new Claim.Replay(new StoredResponse(existing.getResponseStatus(), existing.getResponseBody(), readHeaders(existing.getResponseHeaders())));
    }
  }

  @Override
  public void complete(Key key, String token, StoredResponse response, Duration ttl) {
    Objects.requireNonNull(token, "claim token");
    try {
      int updated = mapper.update(
          null,
          new UpdateWrapper<IdempotencyRecord>()
              .eq("tenant_id", key.tenant()).eq("principal", key.principal()).eq("idempotency_key", key.value())
              .eq("claim_token", token).in("state", "PENDING", "TAKEN")
              .set("state", "COMPLETE")
              .set("response_status", response.status())
              .set("response_body", response.body())
              .set("response_headers", json.writeValueAsString(response.headers()))
              .set("expires_at", clock.instant().plus(ttl)));
      if (updated != 1) {
        log.warn("event=idempotency_record action=complete outcome=not_owned affected_rows={}", updated);
        throw new IllegalStateException("idempotency claim no longer owned; response was not saved");
      }
    } catch (tools.jackson.core.JacksonException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void markTaken(Key key, String token) {
    Objects.requireNonNull(token, "claim token");
    int updated = mapper.update(
        null,
        new UpdateWrapper<IdempotencyRecord>()
            .eq("tenant_id", key.tenant()).eq("principal", key.principal()).eq("idempotency_key", key.value())
            .eq("claim_token", token).in("state", "PENDING", "TAKEN")
            .set("state", "TAKEN"));
    if (updated != 1) {
      log.warn("event=idempotency_record action=mark_taken outcome=not_owned affected_rows={}", updated);
      throw new IllegalStateException("idempotency key no longer held under this claim; the command must not commit");
    }
  }

  @Override
  public void abandon(Key key, String token) {
    Objects.requireNonNull(token, "claim token");
    int deleted = mapper.delete(where(key).eq("claim_token", token).eq("state", "PENDING"));
    log.info("event=idempotency_record action=release outcome={} affected_rows={}",
        deleted > 0 ? "released" : "not_matched", deleted);
  }

  @Override
  public int deleteExpired(int limit) {
    Instant cutoff = clock.instant();
    List<IdempotencyRecord> expired =
        mapper.selectList(new QueryWrapper<IdempotencyRecord>().eq("state", "COMPLETE").le("expires_at", cutoff).last("LIMIT " + limit));
    int deleted = 0;
    for (IdempotencyRecord row : expired) {
      deleted += mapper.delete(where(new Key(row.getTenantId(), row.getPrincipal(), row.getIdempotencyKey()))
          .eq("state", "COMPLETE").le("expires_at", cutoff));
    }
    return deleted;
  }

  private static QueryWrapper<IdempotencyRecord> where(Key key) {
    return new QueryWrapper<IdempotencyRecord>()
        .eq("tenant_id", key.tenant()).eq("principal", key.principal()).eq("idempotency_key", key.value());
  }

  private Map<String, String> readHeaders(String stored) {
    try {
      return stored == null ? Map.of() : json.readValue(stored, HEADERS);
    } catch (tools.jackson.core.JacksonException e) {
      throw new IllegalStateException(e);
    }
  }
}
