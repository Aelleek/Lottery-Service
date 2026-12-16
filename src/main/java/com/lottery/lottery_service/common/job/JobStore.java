package com.lottery.lottery_service.common.job;

import static com.lottery.lottery_service.common.db.DbValues.bytes;
import static com.lottery.lottery_service.common.db.DbValues.instant;
import static com.lottery.lottery_service.common.db.DbValues.utc;
import static com.lottery.lottery_service.common.db.DbValues.uuid;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code job} 테이블을 다룬다. 등록과 lease 검사 저장은 호출한 쪽 트랜잭션에 참여하고, 가져가기와 회수는 자기 트랜잭션에서 한다.
 *
 * <p>시각은 주입한 {@link Clock}으로 정하고 UTC {@code DATETIME(6)}로 저장한다.
 */
@Component
public class JobStore {

  /** DEAD가 된 job마다 등록하는 운영자 알림 job 종류. */
  public static final String OPERATOR_ALERT = "OPERATOR_ALERT";

  private static final String COLUMNS =
      "id, job_type, payload, cursor_json, lease_token, lease_until, attempt_count";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final JobProperties properties;

  /** 저장소를 만든다. */
  public JobStore(
      JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager,
      Clock clock,
      JobProperties properties) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(transactionManager);
    this.clock = clock;
    this.properties = properties;
  }

  /**
   * job을 등록한다. 같은 (종류, 중복 키)가 이미 있으면 아무것도 바꾸지 않는다.
   *
   * @return 새로 등록했으면 {@code true}
   */
  public boolean enqueue(String type, String dedupeKey, String payloadJson, Instant availableAt) {
    try {
      jdbc.update(
          "INSERT INTO job (public_id, job_type, dedupe_key, state, payload, available_at)"
              + " VALUES (?, ?, ?, 'READY', ?, ?)",
          bytes(UUID.randomUUID()),
          type,
          dedupeKey.getBytes(StandardCharsets.UTF_8),
          payloadJson,
          utc(availableAt));
      return true;
    } catch (DuplicateKeyException e) {
      return false;
    }
  }

  /**
   * DEAD로 끝난 job을 처음 상태로 되돌려 다시 실행하게 한다. 진행 위치와 시도 횟수를 지우고 payload를 바꾼다.
   *
   * @return 되돌렸으면 {@code true}. 그 job이 없거나 DEAD가 아니면 {@code false}
   */
  public boolean restartDead(
      String type, String dedupeKey, String payloadJson, Instant availableAt) {
    return jdbc.update(
            "UPDATE job SET state = 'READY', payload = ?, cursor_json = NULL, available_at = ?,"
                + " attempt_count = 0, cancel_requested = FALSE, last_error_code = NULL,"
                + " finished_at = NULL, lease_token = NULL, lease_until = NULL"
                + " WHERE job_type = ? AND dedupe_key = ? AND state = 'DEAD'",
            payloadJson,
            utc(availableAt),
            type,
            dedupeKey.getBytes(StandardCharsets.UTF_8))
        == 1;
  }

  /**
   * 처리할 때가 된 job 하나를 가져가 RUNNING으로 바꾸고 새 lease를 준다. 다른 worker가 잠근 행은 건너뛴다.
   *
   * @return 가져간 job. 처리할 job이 없으면 빈 값
   */
  public Optional<JobLease> claim(List<String> types) {
    if (types.isEmpty()) {
      return Optional.empty();
    }
    return tx.execute(status -> claimInTransaction(types));
  }

  /**
   * 받을 job을 한 상태씩 고른다. 상태를 하나로 정해야 {@code ix_job_due(state, available_at, id)} 순서로 읽고 첫 행에서 멈춘다. 두
   * 상태를 한 번에 고르면 실행할 수 있는 job을 모두 읽어 정렬하며 모두 잠근다.
   */
  static final String CLAIM_SQL =
      "SELECT id, available_at FROM job FORCE INDEX (ix_job_due) WHERE state = ?"
          + " AND job_type IN (%s)"
          + " AND available_at <= ?"
          + " ORDER BY available_at, id LIMIT 1 FOR UPDATE SKIP LOCKED";

  private static boolean earlier(Map<String, Object> a, Map<String, Object> b) {
    int byTime =
        ((LocalDateTime) a.get("available_at")).compareTo((LocalDateTime) b.get("available_at"));
    return byTime != 0
        ? byTime < 0
        : ((Number) a.get("id")).longValue() < ((Number) b.get("id")).longValue();
  }

  private Optional<JobLease> claimInTransaction(List<String> types) {
    Instant now = clock.instant();
    String placeholders = String.join(",", types.stream().map(t -> "?").toList());
    List<Object> params = new ArrayList<>();
    params.add(null);
    params.addAll(types);
    params.add(utc(now));
    Map<String, Object> best = null;
    for (String state : List.of("READY", "RETRY_WAIT")) {
      params.set(0, state);
      List<Map<String, Object>> head =
          jdbc.queryForList(CLAIM_SQL.formatted(placeholders), params.toArray());
      if (!head.isEmpty() && (best == null || earlier(head.get(0), best))) {
        best = head.get(0);
      }
    }
    List<Long> ids = best == null ? List.of() : List.of(((Number) best.get("id")).longValue());
    if (ids.isEmpty()) {
      return Optional.empty();
    }
    long id = ids.get(0);
    UUID token = UUID.randomUUID();
    Instant leaseUntil = now.plus(properties.leaseDuration());
    jdbc.update(
        "UPDATE job SET state = 'RUNNING', lease_token = ?, lease_until = ? WHERE id = ?",
        bytes(token),
        utc(leaseUntil),
        id);
    return Optional.of(
        jdbc.queryForObject("SELECT " + COLUMNS + " FROM job WHERE id = ?", this::lease, id));
  }

  /**
   * 진행 위치를 저장한다. lease가 아직 자기 것이고 만료 전일 때만 저장한다.
   *
   * @throws LeaseLostException lease를 잃었을 때. 호출한 트랜잭션을 rollback해야 한다
   */
  public void saveProgress(JobLease lease, String cursorJson) {
    int changed =
        jdbc.update(
            "UPDATE job SET cursor_json = ? WHERE id = ? AND state = 'RUNNING'"
                + " AND lease_token = ? AND lease_until > ?",
            cursorJson,
            lease.id(),
            bytes(lease.token()),
            utc(clock.instant()));
    requireHeld(lease, changed);
  }

  /**
   * lease를 지금부터 다시 lease 길이만큼 늘린다. 한 걸음이 오래 걸리는 job(발송 슬롯)이 일하는 중에 회수되지 않게 한다. lease가 아직 자기 것이고 만료
   * 전일 때만 늘린다.
   *
   * @throws LeaseLostException lease를 잃었을 때
   */
  public void renewLease(JobLease lease) {
    Instant now = clock.instant();
    int changed =
        jdbc.update(
            "UPDATE job SET lease_until = ? WHERE id = ? AND state = 'RUNNING'"
                + " AND lease_token = ? AND lease_until > ?",
            utc(now.plus(properties.leaseDuration())),
            lease.id(),
            bytes(lease.token()),
            utc(now));
    requireHeld(lease, changed);
  }

  /**
   * job 결과 요약(오류 코드와 결과 JSON)을 남긴다. 다른 저장과 같이 lease가 자기 것이고 만료 전일 때만 바꾼다.
   *
   * @throws LeaseLostException lease를 잃었을 때
   */
  public void saveResult(JobLease lease, String errorCode, String resultJson) {
    Instant now = clock.instant();
    int changed =
        jdbc.update(
            "UPDATE job SET last_error_code = ?, cursor_json = ? WHERE id = ? AND state = 'RUNNING'"
                + " AND lease_token = ? AND lease_until > ?",
            errorCode,
            resultJson,
            lease.id(),
            bytes(lease.token()),
            utc(now));
    requireHeld(lease, changed);
  }

  /**
   * job을 끝낸다(SUCCEEDED).
   *
   * @throws LeaseLostException lease를 잃었을 때
   */
  public void complete(JobLease lease) {
    Instant now = clock.instant();
    int changed =
        jdbc.update(
            "UPDATE job SET state = 'SUCCEEDED', finished_at = ?, lease_token = NULL,"
                + " lease_until = NULL WHERE id = ? AND state = 'RUNNING' AND lease_token = ?"
                + " AND lease_until > ?",
            utc(now),
            lease.id(),
            bytes(lease.token()),
            utc(now));
    requireHeld(lease, changed);
  }

  /**
   * 처리기가 정한 시각까지 RETRY_WAIT로 둔다({@link JobStep.RetryAt}). 시도 횟수는 늘리지 않는다.
   *
   * @throws LeaseLostException lease를 잃었을 때
   */
  public void defer(JobLease lease, String errorCode, Instant retryAt, String cursorJson) {
    Instant now = clock.instant();
    int changed =
        jdbc.update(
            "UPDATE job SET state = 'RETRY_WAIT', last_error_code = ?, cursor_json = ?,"
                + " available_at = ?, lease_token = NULL, lease_until = NULL"
                + " WHERE id = ? AND state = 'RUNNING' AND lease_token = ? AND lease_until > ?",
            errorCode,
            cursorJson,
            utc(retryAt),
            lease.id(),
            bytes(lease.token()),
            utc(now));
    requireHeld(lease, changed);
  }

  /**
   * 처리기가 더 시도하지 않기로 한 job을 DEAD로 두고 운영자 알림 job을 등록한다({@link JobStep.Dead}).
   *
   * @throws LeaseLostException lease를 잃었을 때
   */
  public void kill(JobLease lease, String errorCode) {
    Instant now = clock.instant();
    int changed =
        jdbc.update(
            "UPDATE job SET state = 'DEAD', last_error_code = ?, finished_at = ?,"
                + " lease_token = NULL, lease_until = NULL"
                + " WHERE id = ? AND state = 'RUNNING' AND lease_token = ? AND lease_until > ?",
            errorCode,
            utc(now),
            lease.id(),
            bytes(lease.token()),
            utc(now));
    requireHeld(lease, changed);
    enqueueDeadAlert(lease.id(), lease.type(), now);
  }

  /**
   * 처리 실패를 남긴다. 시도 횟수를 늘리고, 상한에 닿으면 DEAD로 두고 운영자 알림 job을 등록한다. 아니면 {@code retryAt}까지 RETRY_WAIT로
   * 둔다.
   *
   * @return 실패를 남긴 뒤 상태
   * @throws LeaseLostException lease를 잃었을 때
   */
  public JobState fail(JobLease lease, String errorCode, Instant retryAt) {
    Instant now = clock.instant();
    int attempts = lease.attemptCount() + 1;
    JobState next = attempts >= properties.maxAttempts() ? JobState.DEAD : JobState.RETRY_WAIT;
    int changed =
        jdbc.update(
            "UPDATE job SET state = ?, attempt_count = ?, last_error_code = ?, available_at = ?,"
                + " finished_at = ?, lease_token = NULL, lease_until = NULL"
                + " WHERE id = ? AND state = 'RUNNING' AND lease_token = ? AND lease_until > ?",
            next.name(),
            attempts,
            errorCode,
            utc(next == JobState.DEAD ? now : retryAt),
            next == JobState.DEAD ? utc(now) : null,
            lease.id(),
            bytes(lease.token()),
            utc(now));
    requireHeld(lease, changed);
    if (next == JobState.DEAD) {
      enqueueDeadAlert(lease.id(), lease.type(), now);
    }
    return next;
  }

  /**
   * 취소 요청이 있으면 job을 CANCELED로 끝낸다. lease가 자기 것일 때만 바꾼다.
   *
   * @return 취소했으면 {@code true}
   */
  public boolean cancelIfRequested(JobLease lease) {
    int changed =
        jdbc.update(
            "UPDATE job SET state = 'CANCELED', finished_at = ?, lease_token = NULL,"
                + " lease_until = NULL WHERE id = ? AND state = 'RUNNING' AND lease_token = ?"
                + " AND cancel_requested = TRUE",
            utc(clock.instant()),
            lease.id(),
            bytes(lease.token()));
    return changed == 1;
  }

  /**
   * lease가 만료된 RUNNING job을 회수한다. 시도 횟수를 늘려 RETRY_WAIT로 돌리고, 상한에 닿으면 DEAD로 두고 운영자 알림 job을 등록한다. 회수와
   * 알림 등록은 한 트랜잭션이다.
   *
   * @return 회수한 job
   */
  public List<RecoveredJob> recoverExpired() {
    return recoverExpired(job -> {});
  }

  /**
   * {@link #recoverExpired()}와 같고, 회수한 job마다 {@code onRecovered}를 같은 트랜잭션에서 부른다. 그것이 실패하면 회수 전체를
   * 되돌려 다음 회수에서 다시 한다.
   *
   * @return 회수한 job
   */
  public List<RecoveredJob> recoverExpired(Consumer<RecoveredJob> onRecovered) {
    return tx.execute(status -> recoverInTransaction(onRecovered));
  }

  private List<RecoveredJob> recoverInTransaction(Consumer<RecoveredJob> onRecovered) {
    Instant now = clock.instant();
    List<Object[]> expired =
        jdbc.query(
            "SELECT id, job_type, attempt_count FROM job WHERE state = 'RUNNING'"
                + " AND lease_until <= ? ORDER BY id FOR UPDATE",
            (rs, n) -> new Object[] {rs.getLong(1), rs.getString(2), rs.getInt(3)},
            utc(now));
    List<RecoveredJob> recovered = new ArrayList<>();
    for (Object[] row : expired) {
      long id = (Long) row[0];
      String type = (String) row[1];
      int attempts = (Integer) row[2] + 1;
      JobState next = attempts >= properties.maxAttempts() ? JobState.DEAD : JobState.RETRY_WAIT;
      jdbc.update(
          "UPDATE job SET state = ?, attempt_count = ?, last_error_code = 'LEASE_EXPIRED',"
              + " available_at = ?, finished_at = ?, lease_token = NULL, lease_until = NULL"
              + " WHERE id = ?",
          next.name(),
          attempts,
          utc(now),
          next == JobState.DEAD ? utc(now) : null,
          id);
      if (next == JobState.DEAD) {
        enqueueDeadAlert(id, type, now);
      }
      RecoveredJob job = new RecoveredJob(id, type, next, attempts);
      onRecovered.accept(job);
      recovered.add(job);
    }
    return recovered;
  }

  private void enqueueDeadAlert(long jobId, String type, Instant now) {
    if (OPERATOR_ALERT.equals(type)) {
      return;
    }
    enqueue(
        OPERATOR_ALERT,
        "job-dead:" + jobId + ":" + now.toEpochMilli(),
        "{\"kind\":\"JOB_DEAD\",\"jobId\":" + jobId + "}",
        now);
  }

  private static void requireHeld(JobLease lease, int changed) {
    if (changed != 1) {
      throw new LeaseLostException(lease.id());
    }
  }

  private JobLease lease(ResultSet rs, int rowNum) throws SQLException {
    return new JobLease(
        rs.getLong("id"),
        rs.getString("job_type"),
        rs.getString("payload"),
        rs.getString("cursor_json"),
        uuid(rs.getBytes("lease_token")),
        instant(rs.getObject("lease_until", LocalDateTime.class)),
        rs.getInt("attempt_count"));
  }
}
