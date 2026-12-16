package com.lottery.lottery_service.pension.round;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.common.job.JobProperties;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.pension.source.PensionIntroParser.NextRound;
import com.lottery.lottery_service.pension.source.PensionResultListParser;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 연금복권 회차 일정 만들기와 지난 회차 채우기를 MySQL에서 확인한다(12 3절, T70). */
class PensionRoundStoreMySqlTest extends MySqlContainerSupport {

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(Instant.parse("2026-12-04T13:10:00Z"));
  private JdbcTemplate jdbc;
  private PensionRoundStore store;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("pension_round");
  }

  @BeforeEach
  void setUp() throws IOException {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM job");
    jdbc.update("DELETE FROM pension_round");
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    store =
        new PensionRoundStore(
            jdbc, tm, new JobStore(jdbc, tm, clock, new JobProperties(null, null)), clock);
    assertThat(store.backfill(PensionResultListParser.parse(sample()).draws())).isEqualTo(344);
  }

  @Test
  @DisplayName("결과 목록의 지난 회차를 기본 시각(전 주 목 22:00 개시, 목 17:00 마감, 19:05 추첨)으로 채우고, 다시 채워도 늘지 않는다")
  void backfillsPastRounds() throws IOException {
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pension_round", Long.class))
        .isEqualTo(344);
    assertThat(times(344))
        .containsExactly(
            Instant.parse("2026-11-26T13:00:00Z"),
            Instant.parse("2026-12-03T08:00:00Z"),
            Instant.parse("2026-12-03T10:05:00Z"));
    assertThat(store.backfill(PensionResultListParser.parse(sample()).draws())).isZero();
  }

  @Test
  @DisplayName("T70: 소개 응답의 다음 회차는 직전 마감일 22:00 개시, 마감일 19:05 추첨으로 만들고, 이미 있으면 그대로 둔다")
  void plansNextRound() {
    assertThat(store.planNext(new NextRound(345, Instant.parse("2026-12-10T08:00:00Z"))))
        .isEqualTo(PensionRoundStore.PlanOutcome.CREATED);
    assertThat(times(345))
        .containsExactly(
            Instant.parse("2026-12-03T13:00:00Z"),
            Instant.parse("2026-12-10T08:00:00Z"),
            Instant.parse("2026-12-10T10:05:00Z"));
    assertThat(store.planNext(new NextRound(345, Instant.parse("2026-12-10T08:00:00Z"))))
        .isEqualTo(PensionRoundStore.PlanOutcome.EXISTS);
    assertThat(alerts()).isZero();
  }

  @Test
  @DisplayName("T70: 다음 회차가 마지막 + 2면 만들지 않고 운영자 알림을 하루 1건(다음 날 다시 1건), 마감이 직전 + 14일이면 만들고 운영자 알림")
  void alertsOnGapAndIrregularClose() {
    assertThat(store.planNext(new NextRound(346, Instant.parse("2026-12-17T08:00:00Z"))))
        .isEqualTo(PensionRoundStore.PlanOutcome.GAP);
    assertThat(store.planNext(new NextRound(346, Instant.parse("2026-12-17T08:00:00Z"))))
        .isEqualTo(PensionRoundStore.PlanOutcome.GAP);
    assertThat(jdbc.queryForObject("SELECT MAX(round_no) FROM pension_round", Integer.class))
        .isEqualTo(344);
    assertThat(alerts()).isEqualTo(1);
    clock.set(clock.instant().plus(Duration.ofDays(1)));
    assertThat(store.planNext(new NextRound(346, Instant.parse("2026-12-17T08:00:00Z"))))
        .isEqualTo(PensionRoundStore.PlanOutcome.GAP);
    assertThat(alerts()).isEqualTo(2);

    assertThat(store.planNext(new NextRound(345, Instant.parse("2026-12-17T08:00:00Z"))))
        .isEqualTo(PensionRoundStore.PlanOutcome.CREATED_IRREGULAR);
    assertThat(times(345).get(2)).isEqualTo(Instant.parse("2026-12-17T10:05:00Z"));
    assertThat(alerts()).isEqualTo(3);
  }

  @Test
  @DisplayName("소개 응답의 마감이 직전 마감일 22:00보다 늦지 않으면 만들지 않고 운영자에게 알린다")
  void alertsWhenCloseIsNotAfterOpen() {
    assertThat(store.planNext(new NextRound(345, Instant.parse("2026-12-03T12:00:00Z"))))
        .isEqualTo(PensionRoundStore.PlanOutcome.INVALID);
    assertThat(jdbc.queryForObject("SELECT MAX(round_no) FROM pension_round", Integer.class))
        .isEqualTo(344);
    assertThat(alerts()).isEqualTo(1);
  }

  private List<Instant> times(int round) {
    return jdbc
        .queryForList(
            "SELECT sales_open_at, sales_close_at, draw_at FROM pension_round WHERE round_no = ?",
            round)
        .stream()
        .flatMap(
            row ->
                List.of(row.get("sales_open_at"), row.get("sales_close_at"), row.get("draw_at"))
                    .stream())
        .map(v -> ((LocalDateTime) v).toInstant(ZoneOffset.UTC))
        .toList();
  }

  private long alerts() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM job WHERE job_type = 'OPERATOR_ALERT'", Long.class);
  }

  private static String sample() throws IOException {
    try (InputStream in =
        PensionRoundStoreMySqlTest.class.getResourceAsStream(
            "/dhlottery-pension/round-list-all.json")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
