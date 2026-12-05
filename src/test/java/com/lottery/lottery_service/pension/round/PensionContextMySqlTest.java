package com.lottery.lottery_service.pension.round;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.common.job.JobProperties;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.time.Instant;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 연금복권 판매 회차 판단을 MySQL에서 확인한다(12 3절). */
class PensionContextMySqlTest extends MySqlContainerSupport {

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(Instant.parse("2026-12-05T00:00:00Z"));
  private JdbcTemplate jdbc;
  private PensionRoundStore store;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("pension_context");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM pension_round");
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    store =
        new PensionRoundStore(
            jdbc, tm, new JobStore(jdbc, tm, clock, new JobProperties(null, null)), clock);
  }

  @Test
  @DisplayName("일정이 없으면 빈 값, 판매 중이면 그 회차와 추천 가능, 마감 뒤 다음 개시 전이면 방금 마감한 회차와 추천 불가·다음 개시 시각")
  void decidesSellingRound() {
    assertThat(store.context(clock.instant())).isEmpty();
    round(345, "2026-12-03 13:00:00", "2026-12-10 08:00:00", "2026-12-10 10:05:00");

    assertThat(store.context(Instant.parse("2026-12-09T00:00:00Z")))
        .contains(
            new PensionRoundStore.Context(345, Instant.parse("2026-12-10T08:00:00Z"), true, null));
    assertThat(store.context(Instant.parse("2026-12-10T09:00:00Z")))
        .contains(
            new PensionRoundStore.Context(345, Instant.parse("2026-12-10T08:00:00Z"), false, null));

    round(346, "2026-12-10 13:00:00", "2026-12-17 08:00:00", "2026-12-17 10:05:00");
    assertThat(store.context(Instant.parse("2026-12-10T09:00:00Z")))
        .contains(
            new PensionRoundStore.Context(
                345,
                Instant.parse("2026-12-10T08:00:00Z"),
                false,
                Instant.parse("2026-12-10T13:00:00Z")));
    assertThat(store.context(Instant.parse("2026-12-10T13:00:00Z")).orElseThrow().currentRound())
        .isEqualTo(346);
  }

  private void round(int no, String open, String close, String draw) {
    jdbc.update(
        "INSERT INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at)"
            + " VALUES (?, ?, ?, ?)",
        no,
        open,
        close,
        draw);
  }
}
