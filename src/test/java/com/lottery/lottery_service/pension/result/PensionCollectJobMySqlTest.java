package com.lottery.lottery_service.pension.result;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.common.job.JobProperties;
import com.lottery.lottery_service.common.job.JobRunner;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.config.ReleaseMode;
import com.lottery.lottery_service.pension.domain.PensionWinning;
import com.lottery.lottery_service.pension.round.PensionRoundStore;
import com.lottery.lottery_service.pension.source.PensionDraw;
import com.lottery.lottery_service.pension.source.PensionIntroParser;
import com.lottery.lottery_service.pension.source.PensionResultListParser;
import com.lottery.lottery_service.pension.source.PensionSource;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 연금복권 결과 수집 job의 시도 간격, 지연 알림, 지난 회차 채우기를 MySQL에서 확인한다(12 6.1절, T70). */
class PensionCollectJobMySqlTest extends MySqlContainerSupport {

  private static final PensionDraw R344 =
      new PensionDraw(344, LocalDate.of(2026, 12, 3), PensionWinning.of(2, "980317", "023986"));
  private static final PensionDraw R345 =
      new PensionDraw(345, LocalDate.of(2026, 12, 10), PensionWinning.of(1, "574169", "152448"));

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(Instant.parse("2026-12-10T10:00:00Z"));
  private final FakeSource source = new FakeSource();
  private JdbcTemplate jdbc;
  private JobRunner runner;
  private PensionCollectJobHandler handler;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("pension_collect");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM job");
    jdbc.update("UPDATE pension_round SET published_result_id = NULL");
    jdbc.update("DELETE FROM pension_result");
    jdbc.update("DELETE FROM pension_round");
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    JobStore jobs = new JobStore(jdbc, tm, clock, new JobProperties(null, null));
    PensionRoundStore rounds = new PensionRoundStore(jdbc, tm, jobs, clock);
    handler =
        new PensionCollectJobHandler(
            source,
            rounds,
            new PensionResultPublisher(jdbc, tm, jobs, clock, ReleaseMode.PUBLIC),
            jobs,
            jdbc,
            tm,
            clock);
    runner = new JobRunner(jobs, List.of(handler), tm, clock);
    source.draws = List.of(R344);
    handler.compareAll();
    rounds.planNext(new PensionIntroParser.NextRound(345, Instant.parse("2026-12-10T08:00:00Z")));
  }

  @Test
  @DisplayName("매일 비교는 행이 없는 지난 회차를 만들고 게시한다")
  void compareBackfillsAndPublishes() {
    assertThat(
            jdbc.queryForObject(
                "SELECT published_result_id IS NOT NULL FROM pension_round WHERE round_no = 344",
                Boolean.class))
        .isTrue();
  }

  @Test
  @DisplayName("T70: 첫 시도는 추첨일 19:30, 미발표면 5분 뒤 다시. 다음 날 12:00까지 게시되지 않으면 운영자 알림 1건, 게시되면 끝난다")
  void retriesAlertsOnceAndStops() {
    handler.planNear();
    handler.planNear();
    assertThat(waiting()).containsExactly(Instant.parse("2026-12-10T10:30:00Z"));

    clock.set(Instant.parse("2026-12-10T10:30:00Z"));
    runner.runOnce();
    assertThat(waiting()).containsExactly(Instant.parse("2026-12-10T10:35:00Z"));
    assertThat(lastCode()).isEqualTo(PensionCollectJobHandler.NOT_ANNOUNCED);

    source.fail = true;
    clock.set(Instant.parse("2026-12-11T03:00:00Z"));
    runner.runOnce();
    assertThat(lastCode()).isEqualTo(PensionCollectJobHandler.FETCH_ERROR);
    assertThat(waiting()).containsExactly(Instant.parse("2026-12-11T04:00:00Z"));
    clock.set(Instant.parse("2026-12-11T04:00:00Z"));
    runner.runOnce();
    assertThat(delayAlerts()).isEqualTo(1);

    source.fail = false;
    source.draws = List.of(R344, R345);
    clock.set(Instant.parse("2026-12-11T05:00:00Z"));
    runner.runOnce();
    assertThat(waiting()).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT published_result_id IS NOT NULL FROM pension_round WHERE round_no = 345",
                Boolean.class))
        .isTrue();
  }

  @Test
  @DisplayName("T68: 원천이 준 대상 회차가 조 6, 두 6자리 같음, 6자리 5글자면 게시하지 않고 수집 실패(FETCH_ERROR)로 남는다")
  void invalidTargetRoundIsFetchError() {
    handler.planNear();
    String[][] bad = {
      {"\"6\"", "\"574169\"", "\"152448\""},
      {"\"1\"", "\"574169\"", "\"574169\""},
      {"\"1\"", "\"57416\"", "\"152448\""}
    };
    Instant at = Instant.parse("2026-12-10T10:30:00Z");
    for (String[] item : bad) {
      source.body =
          "{\"data\":{\"result\":[{\"psltEpsd\":345,\"psltRflYmd\":\"20261210\",\"wnBndNo\":"
              + item[0]
              + ",\"wnRnkVl\":"
              + item[1]
              + ",\"bnsRnkVl\":"
              + item[2]
              + "},{\"psltEpsd\":344,\"psltRflYmd\":\"20261203\",\"wnBndNo\":\"2\","
              + "\"wnRnkVl\":\"980317\",\"bnsRnkVl\":\"023986\"}]}}";
      clock.set(at);
      runner.runOnce();
      assertThat(lastCode()).isEqualTo(PensionCollectJobHandler.FETCH_ERROR);
      assertThat(waiting()).hasSize(1);
      at = waiting().get(0);
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM pension_result WHERE round_no = 345", Long.class))
        .isZero();
  }

  private List<Instant> waiting() {
    return jdbc
        .queryForList(
            "SELECT available_at FROM job WHERE job_type = ? AND state = 'READY' ORDER BY id",
            LocalDateTime.class,
            PensionCollectJobHandler.JOB)
        .stream()
        .map(t -> t.toInstant(ZoneOffset.UTC))
        .toList();
  }

  private String lastCode() {
    return jdbc.queryForObject(
        "SELECT last_error_code FROM job WHERE job_type = ? AND state = 'SUCCEEDED'"
            + " ORDER BY id DESC LIMIT 1",
        String.class,
        PensionCollectJobHandler.JOB);
  }

  private long delayAlerts() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM job WHERE job_type = 'OPERATOR_ALERT'"
            + " AND JSON_EXTRACT(payload, '$.kind') = 'PENSION_RESULT_DELAYED'",
        Long.class);
  }

  private static final class FakeSource implements PensionSource {

    private List<PensionDraw> draws = new ArrayList<>();
    private boolean fail;
    private String body;

    @Override
    public PensionResultListParser.Result fetchResults() {
      if (body != null) {
        return PensionResultListParser.parse(body);
      }
      if (fail) {
        return new PensionResultListParser.Result(List.of(), List.of(), 0, "NETWORK");
      }
      return new PensionResultListParser.Result(List.copyOf(draws), List.of(), 0, null);
    }

    @Override
    public Optional<PensionIntroParser.NextRound> fetchIntro() {
      return Optional.empty();
    }
  }
}
