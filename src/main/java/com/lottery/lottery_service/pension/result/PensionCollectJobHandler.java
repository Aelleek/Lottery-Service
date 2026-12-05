package com.lottery.lottery_service.pension.result;

import static com.lottery.lottery_service.common.db.DbValues.instant;
import static com.lottery.lottery_service.common.db.DbValues.utc;

import com.lottery.lottery_service.common.job.JobHandler;
import com.lottery.lottery_service.common.job.JobLease;
import com.lottery.lottery_service.common.job.JobStep;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.pension.round.PensionRoundStore;
import com.lottery.lottery_service.pension.source.PensionDraw;
import com.lottery.lottery_service.pension.source.PensionResultListParser;
import com.lottery.lottery_service.pension.source.PensionSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 연금복권 결과 수집 job(12 6.1절). 결과 목록을 한 번 읽어 행이 없는 지난 회차를 채우고, 게시되지 않은 회차와 대상 회차를 게시기에 넘긴다. 대상 회차가 아직
 * 게시되지 않았으면 {@link PensionCollectionSchedule}의 다음 시각에 다음 시도를 등록하고, 추첨 다음 날 12:00이 지나면 지연을 운영자에게 한 번
 * 알린다. 매일 비교({@link #compareAll})는 게시된 모든 회차를 원천과 다시 비교한다. 외부 호출이 있어 실행기의 트랜잭션 밖에서 돈다.
 */
@Slf4j
@Component
public class PensionCollectJobHandler implements JobHandler {

  /** job 종류. */
  public static final String JOB = "PENSION_COLLECT";

  /** 대상 회차가 목록에 없을 때 job에 남기는 코드. */
  public static final String NOT_ANNOUNCED = "RESULT_NOT_PUBLISHED";

  /** 원천 호출이나 검증이 실패했을 때 job에 남기는 코드. */
  public static final String FETCH_ERROR = "RESULT_FETCH_ERROR";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final PensionSource source;
  private final PensionRoundStore rounds;
  private final PensionResultPublisher publisher;
  private final JobStore jobs;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final Clock clock;

  /** 처리기를 만든다. */
  public PensionCollectJobHandler(
      PensionSource source,
      PensionRoundStore rounds,
      PensionResultPublisher publisher,
      JobStore jobs,
      JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    this.source = source;
    this.rounds = rounds;
    this.publisher = publisher;
    this.jobs = jobs;
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(transactionManager);
    this.clock = clock;
  }

  /** 추첨이 하루 안팎인 회차의 첫 수집 시도를 등록한다. 같은 회차를 여러 번 불러도 한 번만 등록된다. */
  public void planNear() {
    Instant now = clock.instant();
    List<Map<String, Object>> near =
        jdbc.queryForList(
            "SELECT round_no, draw_at FROM pension_round WHERE draw_at BETWEEN ? AND ?",
            utc(now.minus(Duration.ofDays(1))),
            utc(now.plus(Duration.ofDays(1))));
    for (Map<String, Object> row : near) {
      int round = ((Number) row.get("round_no")).intValue();
      Instant drawAt = instant((LocalDateTime) row.get("draw_at"));
      schedule(round, drawAt, PensionCollectionSchedule.first(drawAt));
    }
  }

  /** 원천의 모든 회차를 게시본과 비교한다(매일 06:10). 게시되지 않은 회차는 게시하고, 다르면 격리한다. */
  public void compareAll() {
    PensionResultListParser.Result result = source.fetchResults();
    if (result.failed()) {
      log.warn("pension result compare failed code={}", result.failure());
      return;
    }
    rounds.backfill(result.draws());
    long dateMismatch =
        result.draws().stream()
            .map(publisher::receive)
            .filter(o -> o == PensionResultPublisher.Outcome.DATE_MISMATCH)
            .count();
    if (!result.invalidRounds().isEmpty() || result.unreadable() > 0 || dateMismatch > 0) {
      log.warn(
          "pension result list had invalid rounds count={} unreadable={} dateMismatch={}",
          result.invalidRounds().size(),
          result.unreadable(),
          dateMismatch);
    }
  }

  @Override
  public String type() {
    return JOB;
  }

  @Override
  public boolean transactional() {
    return false;
  }

  @Override
  public JobStep step(JobLease lease, String cursorJson) {
    JsonNode payload = MAPPER.readTree(lease.payload());
    int round = payload.path("roundNo").asInt();
    Instant drawAt = Instant.parse(payload.path("drawAt").asString());
    String code = collect(round);
    if (code == null) {
      return new JobStep.Done();
    }
    Instant now = clock.instant();
    Instant next = PensionCollectionSchedule.next(drawAt, now);
    tx.executeWithoutResult(
        status -> {
          jobs.saveResult(lease, code, null);
          if (!now.isBefore(PensionCollectionSchedule.deadline(drawAt))) {
            jobs.enqueue(
                JobStore.OPERATOR_ALERT,
                "pension-result-delayed:" + round,
                "{\"kind\":\"PENSION_RESULT_DELAYED\",\"roundNo\":" + round + "}",
                now);
          }
          if (next != null && !hasWaitingAttempt(round, lease.id())) {
            schedule(round, drawAt, next);
          }
        });
    return new JobStep.Done();
  }

  /**
   * 한 번 수집한다.
   *
   * @return 대상 회차가 게시됐으면 {@code null}, 아니면 job에 남길 코드
   */
  private String collect(int round) {
    PensionResultListParser.Result result = source.fetchResults();
    if (result.failed()) {
      return FETCH_ERROR;
    }
    rounds.backfill(result.draws());
    Set<Integer> waiting =
        new HashSet<>(
            jdbc.queryForList(
                "SELECT round_no FROM pension_round WHERE published_result_id IS NULL",
                Integer.class));
    boolean listed = false;
    for (PensionDraw draw : result.draws()) {
      if (draw.round() == round) {
        listed = true;
      }
      if (draw.round() == round || waiting.contains(draw.round())) {
        publisher.receive(draw);
      }
    }
    if (published(round)) {
      return null;
    }
    return listed || result.invalidRounds().contains(round) ? FETCH_ERROR : NOT_ANNOUNCED;
  }

  private boolean published(int round) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pension_round WHERE round_no = ?"
                + " AND published_result_id IS NOT NULL)",
            Boolean.class,
            round));
  }

  private void schedule(int round, Instant drawAt, Instant at) {
    jobs.enqueue(
        JOB,
        "pension-collect:" + round + ":" + at,
        "{\"roundNo\":" + round + ",\"drawAt\":\"" + drawAt + "\"}",
        at);
  }

  private boolean hasWaitingAttempt(int round, long selfId) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM job WHERE job_type = ? AND id <> ?"
                + " AND state IN ('READY','RETRY_WAIT') AND JSON_EXTRACT(payload, '$.roundNo') = ?)",
            Boolean.class,
            JOB,
            selfId,
            round));
  }
}
