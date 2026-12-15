package com.lottery.lottery_service.result.source;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.common.job.JobProperties;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.common.number.LottoNumber;
import com.lottery.lottery_service.common.number.LottoNumbers;
import com.lottery.lottery_service.result.domain.WinningNumbers;
import com.lottery.lottery_service.result.publish.PrizeProperties;
import com.lottery.lottery_service.result.publish.ReceiveOutcome;
import com.lottery.lottery_service.result.publish.ResultPublisher;
import com.lottery.lottery_service.round.RoundStore;
import com.lottery.lottery_service.round.domain.RoundSchedule;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 과거 회차 결과 채우기(Q21)를 MySQL에서 확인한다. 결과 API 대역은 실제 응답 모양(주변 최대 10회차, 최신 회차까지)을 만든다. */
class ResultBackfillMySqlTest extends MySqlContainerSupport {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-15T14:00:00Z"), ZoneOffset.UTC);
  private static final LocalDate FIRST_DRAW = LocalDate.of(2002, 12, 7);

  private static DataSource dataSource;

  private JdbcTemplate jdbc;
  private ResultPublisher publisher;
  private RoundStore rounds;
  private FakeApi api;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("result_backfill");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM job");
    jdbc.update("UPDATE lotto_round SET published_result_id = NULL");
    jdbc.update("DELETE FROM draw_prize");
    jdbc.update("DELETE FROM draw_result");
    jdbc.update("DELETE FROM lotto_round");
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    rounds = new RoundStore(jdbc, tm);
    publisher =
        new ResultPublisher(
            jdbc,
            tm,
            new JobStore(jdbc, tm, CLOCK, new JobProperties(null, null)),
            new PrizeProperties(null, null),
            CLOCK);
    api = new FakeApi(12);
  }

  @Test
  @DisplayName("빈 DB에서 1~12회를 두 번 불러 채우고, 회차 일정 행은 추첨일과 기본 일정으로 봉인해 만든다")
  void fillsEmptyDatabase() throws Exception {
    ResultBackfill.Report report = backfill().run(1, 12);

    assertThat(report.calls()).isEqualTo(2);
    assertThat(api.requested).containsExactly(1, 11);
    assertThat(report.outcomes()).containsExactly(Map.entry(ReceiveOutcome.PUBLISHED, 12));
    assertThat(report.clean()).isTrue();
    assertThat(count("lotto_round WHERE published_result_id IS NOT NULL")).isEqualTo(12);
    assertThat(count("job WHERE job_type = 'EVALUATE_RESULT'")).isEqualTo(12);
    Map<String, Object> first = jdbc.queryForMap("SELECT * FROM lotto_round WHERE round_no = 1");
    assertThat(first.get("sales_open_at")).isEqualTo(LocalDateTime.parse("2002-11-30T21:00:00"));
    assertThat(first.get("sales_close_at")).isEqualTo(LocalDateTime.parse("2002-12-07T11:00:00"));
    assertThat(first.get("draw_at")).isEqualTo(LocalDateTime.parse("2002-12-07T11:35:00"));
    assertThat(first.get("cutoff_state")).isEqualTo("SEALED");
    assertThat(first.get("cutoff_close_at")).isEqualTo(first.get("sales_close_at"));
    assertThat(
            jdbc.queryForObject(
                "SELECT d.numbers_key FROM lotto_round r JOIN draw_result d"
                    + " ON d.id = r.published_result_id WHERE r.round_no = 7",
                String.class))
        .isEqualTo(FakeApi.winning(7).main().key());
  }

  @Test
  @DisplayName("다시 돌리면 같은 결과로 보고 행을 더 만들지 않으며, 이미 있는 회차 일정은 덮지 않는다")
  void rerunAndExistingRounds() throws Exception {
    Instant open = Instant.parse("2002-12-02T00:00:00Z");
    rounds.register(
        new RoundSchedule(
            3, open, open.plus(Duration.ofDays(5)), open.plus(Duration.ofDays(6)), 4));
    backfill().run(1, 12);

    ResultBackfill.Report again = backfill().run(1, 12);

    assertThat(again.outcomes()).containsExactly(Map.entry(ReceiveOutcome.SAME_AS_PUBLISHED, 12));
    assertThat(count("lotto_round")).isEqualTo(12);
    assertThat(count("draw_result")).isEqualTo(12);
    Map<String, Object> third = jdbc.queryForMap("SELECT * FROM lotto_round WHERE round_no = 3");
    assertThat(third.get("schedule_version")).isEqualTo(4L);
    assertThat(third.get("sales_open_at")).isEqualTo(LocalDateTime.parse("2002-12-02T00:00:00"));
    assertThat(third.get("cutoff_state")).isEqualTo("OPEN");
  }

  @Test
  @DisplayName("게시본과 다른 결과는 격리하고 깨끗하지 않은 결과로 본다")
  void quarantinesDifferentResult() throws Exception {
    backfill().run(1, 12);
    api.shift = 1;

    ResultBackfill.Report report = backfill().run(5, 5);

    assertThat(report.outcomes()).containsExactly(Map.entry(ReceiveOutcome.QUARANTINED, 1));
    assertThat(report.clean()).isFalse();
    assertThat(count("draw_result WHERE state = 'QUARANTINED' AND round_no = 5")).isEqualTo(1);
    assertThat(count("lotto_round WHERE cleanup_held = TRUE")).isEqualTo(1);
  }

  @Test
  @DisplayName("발표되지 않은 회차는 실패로 남기고, 다섯 번 연달아 받은 것이 없으면 남은 회차를 멈춤으로 남긴다")
  void stopsAfterEmptyCalls() throws Exception {
    ResultBackfill.Report report = backfill().run(1, 30);

    assertThat(report.calls()).isEqualTo(2 + ResultBackfill.MAX_EMPTY_CALLS);
    assertThat(report.outcomes()).containsExactly(Map.entry(ReceiveOutcome.PUBLISHED, 12));
    assertThat(report.failures()).hasSize(18);
    assertThat(report.failures().subList(0, 5))
        .extracting(ResultBackfill.Failure::reason)
        .containsOnly("NOT_ANNOUNCED");
    assertThat(report.failures().subList(5, 18))
        .extracting(ResultBackfill.Failure::reason)
        .containsOnly("STOPPED");
    assertThat(report.clean()).isFalse();
    assertThat(count("lotto_round")).isEqualTo(12);
  }

  @Test
  @DisplayName("결과 API가 계속 오류면 회차마다 사유를 남기고 다섯 번 뒤 멈춘다")
  void stopsOnRepeatedErrors() throws Exception {
    DrawSource failing =
        new DrawSource() {
          @Override
          public ParsedDraw fetch(int roundNo) {
            throw new UnsupportedOperationException();
          }

          @Override
          public DrawResponseParser.Listing fetchAround(int roundNo) {
            return new DrawResponseParser.Listing(List.of(), "HTTP_503");
          }
        };

    ResultBackfill.Report report =
        new ResultBackfill(failing, publisher, jdbc, CLOCK, Duration.ZERO).run(1, 20);

    assertThat(report.calls()).isEqualTo(ResultBackfill.MAX_EMPTY_CALLS);
    assertThat(report.failures().subList(0, 5))
        .extracting(ResultBackfill.Failure::reason)
        .containsOnly("HTTP_503");
    assertThat(report.failures().subList(5, 20))
        .extracting(ResultBackfill.Failure::reason)
        .containsOnly("STOPPED");
    assertThat(count("lotto_round")).isZero();
  }

  @Test
  @DisplayName("추첨일이 지금보다 뒤이거나 없는 회차는 일정 행을 만들지 않고 실패로 남긴다")
  void skipsRoundsWithoutPastDate() throws Exception {
    api.dates.put(2, "20991231");
    api.dates.put(3, "2002-12-21");

    ResultBackfill.Report report = backfill().run(1, 4);

    assertThat(report.failures())
        .containsExactly(
            new ResultBackfill.Failure(2, "NOT_PAST"), new ResultBackfill.Failure(3, "DATE"));
    assertThat(count("lotto_round")).isEqualTo(2);
    assertThat(count("lotto_round WHERE round_no IN (2, 3)")).isZero();
  }

  private ResultBackfill backfill() {
    return new ResultBackfill(api, publisher, jdbc, CLOCK, Duration.ZERO);
  }

  private int count(String fromWhere) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + fromWhere, Integer.class);
  }

  /** 요청 회차부터 최대 10회차, 최신 회차까지 주는 결과 API 대역. */
  private static final class FakeApi implements DrawSource {

    private final int latest;
    private final List<Integer> requested = new ArrayList<>();
    private final Map<Integer, String> dates = new HashMap<>();
    private int shift;

    FakeApi(int latest) {
      this.latest = latest;
    }

    static WinningNumbers winning(int round) {
      int base = round % 30;
      return new WinningNumbers(
          LottoNumbers.of(base + 1, base + 3, base + 5, base + 7, base + 9, base + 11),
          LottoNumber.of(base + 13));
    }

    @Override
    public ParsedDraw fetch(int roundNo) {
      throw new UnsupportedOperationException();
    }

    @Override
    public DrawResponseParser.Listing fetchAround(int roundNo) {
      requested.add(roundNo);
      List<String> items = new ArrayList<>();
      for (int r = Math.min(roundNo + 9, latest); r >= roundNo; r--) {
        items.add(item(r));
      }
      return DrawResponseParser.parseAll("{\"data\":{\"list\":[" + String.join(",", items) + "]}}");
    }

    private String item(int round) {
      List<LottoNumber> main = winning(round).main().numbers();
      StringBuilder json = new StringBuilder("{\"ltEpsd\":").append(round);
      for (int i = 0; i < main.size(); i++) {
        json.append(",\"tm").append(i + 1).append("WnNo\":").append(main.get(i).value() + shift);
      }
      String date =
          dates.getOrDefault(
              round, FIRST_DRAW.plusWeeks(round - 1L).format(DateTimeFormatter.BASIC_ISO_DATE));
      return json.append(",\"bnsWnNo\":")
          .append(winning(round).bonus().value() + shift)
          .append(String.format(Locale.ROOT, ",\"ltRflYmd\":\"%s\"", date))
          .append(",\"rnk1WnNope\":1,\"rnk1WnAmt\":1000000000}")
          .toString();
    }
  }
}
