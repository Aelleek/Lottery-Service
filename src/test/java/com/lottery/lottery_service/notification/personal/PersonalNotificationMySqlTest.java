package com.lottery.lottery_service.notification.personal;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.account.access.LoginAllowlist;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.job.JobProperties;
import com.lottery.lottery_service.common.job.JobRunner;
import com.lottery.lottery_service.common.job.JobState;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.common.number.LottoNumber;
import com.lottery.lottery_service.common.number.LottoNumbers;
import com.lottery.lottery_service.config.ReleaseMode;
import com.lottery.lottery_service.notification.NotificationPlanCloser;
import com.lottery.lottery_service.notification.NotificationTargetQuery;
import com.lottery.lottery_service.result.domain.WinningNumbers;
import com.lottery.lottery_service.result.evaluate.EvaluationStore;
import com.lottery.lottery_service.result.publish.PrizeProperties;
import com.lottery.lottery_service.result.publish.ResultPublisher;
import com.lottery.lottery_service.result.source.OfficialDraw;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 개인 사용 릴리스의 Discord 당첨 알림 job을 MySQL에서 확인한다(11 6절, T78, T79). */
class PersonalNotificationMySqlTest extends MySqlContainerSupport {

  private static final int ROUND = 1200;
  private static final Instant DRAW = Instant.parse("2026-11-14T11:35:00Z");
  private static final Instant DEADLINE = Instant.parse("2026-11-15T03:00:00Z");
  private static final String OWNER = "104400000000000000001";

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(DRAW.plus(Duration.ofMinutes(20)));
  private final FakeWebhook webhook = new FakeWebhook();
  private JdbcTemplate jdbc;
  private DataSourceTransactionManager tm;
  private JobStore jobs;
  private JobRunner runner;
  private long owner;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("personal_notification");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    for (String t :
        List.of(
            "personal_notification",
            "winning_evaluation",
            "job",
            "lotto_record",
            "oauth_account",
            "actor_subject",
            "member")) {
      jdbc.update("DELETE FROM " + t);
    }
    jdbc.update("UPDATE lotto_round SET published_result_id = NULL");
    jdbc.update("DELETE FROM draw_prize");
    jdbc.update("DELETE FROM draw_result");
    jdbc.update("DELETE FROM lotto_round");
    jdbc.update(
        "INSERT INTO lotto_round (round_no, sales_open_at, sales_close_at, draw_at, schedule_version,"
            + " cutoff_state, cutoff_sealed_at, cutoff_close_at) VALUES (?, '2026-11-07 21:00:00',"
            + " '2026-11-14 11:00:00', '2026-11-14 11:35:00', 1, 'SEALED', '2026-11-14 11:00:00',"
            + " '2026-11-14 11:00:00')",
        ROUND);
    tm = new DataSourceTransactionManager(dataSource);
    jobs = new JobStore(jdbc, tm, clock, new JobProperties(null, null));
    AccountStore accounts = new AccountStore(jdbc, tm, clock);
    long ownerSubject = accounts.login(OAuthProvider.GOOGLE, OWNER).subjectId();
    owner =
        jdbc.queryForObject(
            "SELECT member_id FROM actor_subject WHERE id = ?", Long.class, ownerSubject);
    long loserSubject = accounts.login(OAuthProvider.GOOGLE, "105500000000000000002").subjectId();
    record(ownerSubject, "01 02 03 04 10 11", true);
    record(loserSubject, "01 02 20 21 22 23", true);
    LoginAllowlist allowlist =
        new LoginAllowlist(
            ReleaseMode.PERSONAL,
            List.of(
                new LoginAllowlist.Entry(OAuthProvider.GOOGLE, OWNER, "주인"),
                new LoginAllowlist.Entry(OAuthProvider.GOOGLE, "105500000000000000002", "친구")));
    PersonalNotificationJobHandler handler =
        new PersonalNotificationJobHandler(
            jdbc,
            tm,
            new NotificationTargetQuery(jdbc),
            webhook,
            allowlist,
            clock,
            ReleaseMode.PERSONAL,
            "https://lotto.example.ts.net/");
    runner = new JobRunner(jobs, List.of(handler), tm, clock);
    new ResultPublisher(
            jdbc, tm, jobs, new PrizeProperties(null, null), clock, ReleaseMode.PERSONAL)
        .receive(
            new OfficialDraw(
                ROUND,
                new WinningNumbers(LottoNumbers.of(1, 2, 3, 4, 5, 6), LottoNumber.of(7)),
                null,
                null,
                new byte[32]));
    jdbc.update("DELETE FROM job WHERE job_type <> ?", PersonalNotificationJobHandler.JOB);
  }

  @Test
  @DisplayName(
      "T78: 판정이 끝날 때까지 기다리고, Discord 500 두 번 뒤 성공하면 메시지 1건과 행 1개다. 같은 job을 다시 돌려도 더 보내지 않는다")
  void retriesThenSendsOnce() {
    assertThat(run()).contains(JobState.RETRY_WAIT);
    assertThat(lastError()).isEqualTo("EVALUATION_PENDING");
    assertThat(webhook.contents).isEmpty();
    evaluate();

    webhook.plan(500, 500);
    advanceToJob();
    assertThat(run()).contains(JobState.RETRY_WAIT);
    assertThat(availableAt()).isEqualTo(clock.instant().plus(Duration.ofMinutes(1)));
    advanceToJob();
    assertThat(run()).contains(JobState.RETRY_WAIT);
    assertThat(availableAt()).isEqualTo(clock.instant().plus(Duration.ofMinutes(5)));
    advanceToJob();
    assertThat(run()).contains(JobState.SUCCEEDED);

    assertThat(webhook.delivered).hasSize(1);
    assertThat(webhook.delivered.get(0))
        .contains("주인님")
        .contains("로또 1200회")
        .contains("구매 4등 1건")
        .contains("https://lotto.example.ts.net/")
        .doesNotContain("친구")
        .doesNotContain("10")
        .doesNotContain("11");
    assertThat(rows()).isEqualTo(1);

    jdbc.update(
        "UPDATE job SET state = 'READY', available_at = ? WHERE job_type = ?",
        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
        PersonalNotificationJobHandler.JOB);
    assertThat(run()).contains(JobState.SUCCEEDED);
    assertThat(webhook.delivered).hasSize(1);
    assertThat(rows()).isEqualTo(1);
    assertThat(close()).isTrue();
  }

  @Test
  @DisplayName("Discord가 429를 주면 Retry-After만큼 기다린다")
  void followsRetryAfter() {
    evaluate();
    webhook.planRetryAfter(Duration.ofSeconds(7));

    assertThat(run()).contains(JobState.RETRY_WAIT);
    assertThat(lastError()).isEqualTo("DISCORD_429");
    assertThat(availableAt()).isEqualTo(clock.instant().plusSeconds(7));
  }

  @Test
  @DisplayName("T79: 추첨 다음 날 12:00까지 Discord가 실패하면 job은 DEAD, 운영자 알림 1건이고 그 회차의 알림 계획은 완료된다")
  void deadAfterDeadline() {
    evaluate();
    webhook.alwaysFail = true;
    Optional<JobState> state = Optional.empty();
    int attempts = 0;
    while (attempts < 100) {
      attempts++;
      state = run();
      if (state.equals(Optional.of(JobState.DEAD))) {
        break;
      }
      assertThat(availableAt()).isBeforeOrEqualTo(DEADLINE);
      advanceToJob();
    }

    assertThat(state).contains(JobState.DEAD);
    assertThat(clock.instant()).isEqualTo(DEADLINE);
    assertThat(lastError()).isEqualTo("DISCORD_500");
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM job WHERE job_type = 'OPERATOR_ALERT'", Long.class))
        .isEqualTo(1);
    assertThat(rows()).isZero();
    assertThat(close()).isTrue();
  }

  @Test
  @DisplayName("개인 알림 job이 끝나기 전에는 personal 모드의 알림 계획을 닫지 않는다")
  void planStaysOpenWhileJobRuns() {
    evaluate();
    assertThat(close()).isFalse();
  }

  private void record(long subject, String numbers, boolean purchased) {
    jdbc.update(
        "INSERT INTO lotto_record (public_id, owner_subject_id, round_no, numbers_key, created_at,"
            + " purchased, purchased_at) VALUES (UUID_TO_BIN(UUID()), ?, ?, ?, '2026-11-10 00:00:00',"
            + " ?, '2026-11-10 00:00:00')",
        subject,
        ROUND,
        numbers,
        purchased);
  }

  private void evaluate() {
    long resultId = jdbc.queryForObject("SELECT published_result_id FROM lotto_round", Long.class);
    new TransactionTemplate(tm)
        .execute(s -> new EvaluationStore(jdbc).evaluateBatch(resultId, 0, 100));
  }

  private Optional<JobState> run() {
    return runner.runOnce();
  }

  private void advanceToJob() {
    clock.set(availableAt());
  }

  private Instant availableAt() {
    return jdbc.queryForObject(
            "SELECT available_at FROM job WHERE job_type = ?",
            LocalDateTime.class,
            PersonalNotificationJobHandler.JOB)
        .toInstant(ZoneOffset.UTC);
  }

  private String lastError() {
    return jdbc.queryForObject(
        "SELECT last_error_code FROM job WHERE job_type = ?",
        String.class,
        PersonalNotificationJobHandler.JOB);
  }

  private long rows() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM personal_notification WHERE member_id = ? AND lottery_kind = 'LOTTO'"
            + " AND round_no = ?",
        Long.class,
        owner,
        ROUND);
  }

  private boolean close() {
    NotificationPlanCloser closer = new NotificationPlanCloser(jdbc, clock, ReleaseMode.PERSONAL);
    return Boolean.TRUE.equals(new TransactionTemplate(tm).execute(s -> closer.closeIfDone(ROUND)));
  }

  private static final class FakeWebhook extends PersonalWebhook {

    private final Deque<PersonalWebhook.Result> planned = new ArrayDeque<>();
    private final List<String> contents = new ArrayList<>();
    private final List<String> delivered = new ArrayList<>();
    private boolean alwaysFail;

    FakeWebhook() {
      super("https://discord.invalid/api/webhooks/1/token");
    }

    void plan(int... statuses) {
      for (int status : statuses) {
        planned.add(new PersonalWebhook.Result(false, "DISCORD_" + status, Optional.empty()));
      }
    }

    void planRetryAfter(Duration wait) {
      planned.add(new PersonalWebhook.Result(false, "DISCORD_429", Optional.of(wait)));
    }

    @Override
    public PersonalWebhook.Result send(String content) {
      contents.add(content);
      if (alwaysFail) {
        return new PersonalWebhook.Result(false, "DISCORD_500", Optional.empty());
      }
      PersonalWebhook.Result next = planned.poll();
      if (next != null) {
        return next;
      }
      delivered.add(content);
      return new PersonalWebhook.Result(true, null, Optional.empty());
    }
  }
}
