package com.lottery.lottery_service.notification.personal;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.account.access.LoginAllowlist;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.job.JobProperties;
import com.lottery.lottery_service.common.job.JobRunner;
import com.lottery.lottery_service.common.job.JobState;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.config.ReleaseMode;
import com.lottery.lottery_service.notification.NotificationTargetQuery;
import com.lottery.lottery_service.pension.domain.PensionWinning;
import com.lottery.lottery_service.pension.result.PensionResultPublisher;
import com.lottery.lottery_service.pension.source.PensionDraw;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.time.Instant;
import java.time.LocalDate;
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

/** 연금복권 Discord 개인 당첨 알림의 대상과 문구를 MySQL에서 확인한다(12 7절, T74). */
class PensionNotificationMySqlTest extends MySqlContainerSupport {

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(Instant.parse("2026-12-03T10:40:00Z"));
  private final List<String> sent = new ArrayList<>();
  private JdbcTemplate jdbc;
  private JobRunner runner;
  private PensionResultPublisher publisher;
  private long owner;
  private long friend;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("pension_notification");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    for (String t : List.of("personal_notification", "job", "pension_record", "oauth_account")) {
      jdbc.update("DELETE FROM " + t);
    }
    jdbc.update("UPDATE pension_round SET published_result_id = NULL");
    jdbc.update("DELETE FROM pension_result");
    jdbc.update("DELETE FROM pension_round");
    jdbc.update("DELETE FROM actor_subject");
    jdbc.update("DELETE FROM member");
    jdbc.update(
        "INSERT INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at)"
            + " VALUES (344, '2026-11-26 13:00:00', '2026-12-03 08:00:00', '2026-12-03 10:05:00')");
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    AccountStore accounts = new AccountStore(jdbc, tm, clock);
    owner = accounts.login(OAuthProvider.GOOGLE, "g-owner").subjectId();
    friend = accounts.login(OAuthProvider.GOOGLE, "g-friend").subjectId();
    JobStore jobs = new JobStore(jdbc, tm, clock, new JobProperties(null, null));
    PersonalWebhook webhook =
        new PersonalWebhook("https://discord.invalid/api/webhooks/1/t") {
          @Override
          public Result send(String content) {
            sent.add(content);
            return new Result(true, null, Optional.empty());
          }
        };
    PersonalNotificationJobHandler handler =
        new PersonalNotificationJobHandler(
            jdbc,
            tm,
            new NotificationTargetQuery(jdbc),
            webhook,
            new LoginAllowlist(
                ReleaseMode.PERSONAL,
                List.of(
                    new LoginAllowlist.Entry(OAuthProvider.GOOGLE, "g-owner", "주인"),
                    new LoginAllowlist.Entry(OAuthProvider.GOOGLE, "g-friend", "친구"))),
            clock,
            ReleaseMode.PERSONAL,
            "");
    runner = new JobRunner(jobs, List.of(handler), tm, clock);
    publisher = new PensionResultPublisher(jdbc, tm, jobs, clock, ReleaseMode.PERSONAL);
  }

  @Test
  @DisplayName(
      "T74: 첫 게시 전 구매 6등은 알리고, 첫 게시 전 추천만 받은 4등, 첫 게시 뒤 등록한 1등, 첫 게시 뒤 구매 표시한 추천 3등은 알리지 않는다. 추천 보너스는 알린다")
  void notifiesOnlyEligibleRecords() {
    record(owner, 1, "000017", "2026-12-01 00:00:00", "2026-12-01 00:00:00", null);
    record(owner, 1, "990317", "2026-12-01 00:00:00", null, "2026-12-01 00:00:00");
    record(owner, 1, "080317", "2026-12-01 00:00:00", "2026-12-04 00:00:00", "2026-12-01 00:00:00");
    record(friend, 4, "023986", "2026-12-01 00:00:00", null, "2026-12-01 00:00:00");

    publisher.receive(
        new PensionDraw(344, LocalDate.of(2026, 12, 3), PensionWinning.of(2, "980317", "023986")));
    record(owner, 2, "980317", "2026-12-04 00:00:00", "2026-12-04 00:00:00", null);

    assertThat(runner.runOnce()).contains(JobState.SUCCEEDED);
    assertThat(sent)
        .containsExactly(
            "[당첨 알림] 주인님, 연금복권 344회 결과: 구매 6등 1건.", "[당첨 알림] 친구님, 연금복권 344회 결과: 추천 보너스 1건.");
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM personal_notification WHERE lottery_kind = 'PENSION'",
                Long.class))
        .isEqualTo(2);
  }

  @Test
  @DisplayName("당첨 기록이 없으면 보내지 않고 job은 끝난다")
  void nothingToSend() {
    record(owner, 1, "111111", "2026-12-01 00:00:00", "2026-12-01 00:00:00", null);
    publisher.receive(
        new PensionDraw(344, LocalDate.of(2026, 12, 3), PensionWinning.of(2, "980317", "023986")));

    assertThat(runner.runOnce()).contains(JobState.SUCCEEDED);
    assertThat(sent).isEmpty();
  }

  private void record(
      long subject,
      int group,
      String digits,
      String created,
      String purchasedAt,
      String recommended) {
    jdbc.update(
        "INSERT INTO pension_record (public_id, owner_subject_id, round_no, group_no, digits,"
            + " recommended_at, purchased, purchased_at, created_at)"
            + " VALUES (UUID_TO_BIN(UUID()), ?, 344, ?, ?, ?, ?, ?, ?)",
        subject,
        group,
        digits,
        recommended,
        purchasedAt != null,
        purchasedAt,
        created);
  }
}
