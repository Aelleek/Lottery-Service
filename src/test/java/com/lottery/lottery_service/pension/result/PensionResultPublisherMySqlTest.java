package com.lottery.lottery_service.pension.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.job.JobProperties;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.config.ReleaseMode;
import com.lottery.lottery_service.notification.personal.PersonalNotificationJobHandler;
import com.lottery.lottery_service.pension.domain.PensionWinning;
import com.lottery.lottery_service.pension.source.PensionDraw;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 연금복권 결과 게시·격리·승인·직접 등록을 MySQL에서 확인한다(12 6.1·6.2절, T69). */
class PensionResultPublisherMySqlTest extends MySqlContainerSupport {

  private static final int ROUND = 344;
  private static final LocalDate DRAW_DATE = LocalDate.of(2026, 12, 3);
  private static final PensionWinning OFFICIAL = PensionWinning.of(2, "980317", "023986");
  private static final PensionWinning OTHER = PensionWinning.of(2, "980318", "023986");

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(Instant.parse("2026-12-03T10:40:00Z"));
  private JdbcTemplate jdbc;
  private PensionResultPublisher publisher;
  private long admin;
  private long subject;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("pension_publish");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    for (String t : List.of("job", "pension_record", "oauth_account", "actor_subject", "member")) {
      if ("oauth_account".equals(t)) {
        jdbc.update("UPDATE pension_round SET published_result_id = NULL");
        jdbc.update("DELETE FROM pension_result");
        jdbc.update("DELETE FROM pension_round");
      }
      jdbc.update("DELETE FROM " + t);
    }
    jdbc.update(
        "INSERT INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at)"
            + " VALUES (?, '2026-11-26 13:00:00', '2026-12-03 08:00:00', '2026-12-03 10:05:00')",
        ROUND);
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    AccountStore accounts = new AccountStore(jdbc, tm, clock);
    admin = accounts.login(OAuthProvider.GOOGLE, "admin").memberId();
    subject = accounts.login(OAuthProvider.GOOGLE, "owner").subjectId();
    publisher =
        new PensionResultPublisher(
            jdbc,
            tm,
            new JobStore(jdbc, tm, clock, new JobProperties(null, null)),
            clock,
            ReleaseMode.PERSONAL);
  }

  @Test
  @DisplayName(
      "T69: 첫 수집은 게시하고 개인 알림 job을 넣는다. 같은 값을 다시 받으면 변화 없음, 다른 값을 두 번 받으면 격리 행 1개와 운영자 알림 1건, 게시본 유지")
  void publishesThenQuarantinesOnce() {
    assertThat(publisher.receive(draw(OFFICIAL)))
        .isEqualTo(PensionResultPublisher.Outcome.PUBLISHED);
    long published = publishedId();
    assertThat(version()).isEqualTo(1);
    assertThat(jobs(PersonalNotificationJobHandler.JOB)).isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT first_published_at IS NOT NULL FROM pension_round", Boolean.class))
        .isTrue();

    assertThat(publisher.receive(draw(OFFICIAL)))
        .isEqualTo(PensionResultPublisher.Outcome.SAME_AS_PUBLISHED);
    assertThat(publisher.receive(draw(OTHER)))
        .isEqualTo(PensionResultPublisher.Outcome.QUARANTINED);
    assertThat(publisher.receive(draw(OTHER)))
        .isEqualTo(PensionResultPublisher.Outcome.ALREADY_QUARANTINED);

    assertThat(publishedId()).isEqualTo(published);
    assertThat(version()).isEqualTo(1);
    assertThat(rows("QUARANTINED")).isEqualTo(1);
    assertThat(jobs("OPERATOR_ALERT")).isEqualTo(1);
    assertThat(jobs(PersonalNotificationJobHandler.JOB)).isEqualTo(1);
  }

  @Test
  @DisplayName("회차 행이 없거나 추첨일이 회차와 다르면 게시하지 않는다")
  void rejectsMissingRoundOrDate() {
    assertThat(publisher.receive(new PensionDraw(345, DRAW_DATE.plusDays(7), OFFICIAL)))
        .isEqualTo(PensionResultPublisher.Outcome.ROUND_MISSING);
    assertThat(publisher.receive(new PensionDraw(ROUND, DRAW_DATE.minusDays(1), OFFICIAL)))
        .isEqualTo(PensionResultPublisher.Outcome.DATE_MISMATCH);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pension_result", Long.class)).isZero();
  }

  @Test
  @DisplayName("격리 승인은 새 게시본으로 바꾸고 이전 게시본을 SUPERSEDED로 둔다. 등수가 바뀐 회원 수를 알리고, 오래된 게시 버전은 거부한다")
  void approvesQuarantined() {
    publisher.receive(draw(OFFICIAL));
    long first = publishedId();
    record(2, "980317");
    record(3, "000007");
    publisher.receive(draw(OTHER));
    long quarantined =
        jdbc.queryForObject(
            "SELECT id FROM pension_result WHERE state = 'QUARANTINED'", Long.class);

    assertCode(() -> publisher.approve(quarantined, 0), ErrorCode.VERSION_CONFLICT);
    publisher.approve(quarantined, 1);

    assertThat(publishedId()).isEqualTo(quarantined);
    assertThat(version()).isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT state FROM pension_result WHERE id = ?", String.class, first))
        .isEqualTo("SUPERSEDED");
    assertThat(
            jdbc.queryForObject(
                "SELECT JSON_EXTRACT(payload, '$.changed') FROM job WHERE job_type = 'OPERATOR_ALERT'"
                    + " AND JSON_EXTRACT(payload, '$.kind') = 'PENSION_RESULT_CORRECTED'",
                Integer.class))
        .isEqualTo(1);
    assertThat(jobs(PersonalNotificationJobHandler.JOB)).isEqualTo(1);
    assertCode(() -> publisher.approve(quarantined, 2), ErrorCode.NOT_FOUND);
  }

  @Test
  @DisplayName("직접 등록은 추첨 뒤 게시본이 없을 때만 바로 게시하고, 원천이 같은 값을 주면 확인 시각만, 다른 값이면 격리한다")
  void manualRegistration() {
    clock.set(Instant.parse("2026-12-03T10:00:00Z"));
    assertCode(
        () -> publisher.registerManual(ROUND, OFFICIAL, admin, 0), ErrorCode.DRAW_NOT_FINISHED);
    clock.set(Instant.parse("2026-12-03T10:40:00Z"));
    assertCode(
        () -> publisher.registerManual(ROUND, OFFICIAL, admin, 5), ErrorCode.VERSION_CONFLICT);
    assertCode(() -> publisher.registerManual(999, OFFICIAL, admin, 0), ErrorCode.NOT_FOUND);

    long id = publisher.registerManual(ROUND, OFFICIAL, admin, 0);
    assertThat(publishedId()).isEqualTo(id);
    assertCode(
        () -> publisher.registerManual(ROUND, OFFICIAL, admin, 1),
        ErrorCode.RESULT_ALREADY_PUBLISHED);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM job WHERE JSON_EXTRACT(payload, '$.kind') ="
                    + " 'PENSION_RESULT_MANUAL_REGISTERED'",
                Long.class))
        .isEqualTo(1);

    assertThat(publisher.receive(draw(OFFICIAL)))
        .isEqualTo(PensionResultPublisher.Outcome.SAME_AS_PUBLISHED);
    assertThat(
            jdbc.queryForObject(
                "SELECT api_confirmed_at IS NOT NULL FROM pension_result WHERE id = ?",
                Boolean.class,
                id))
        .isTrue();
    assertThat(publisher.receive(draw(OTHER)))
        .isEqualTo(PensionResultPublisher.Outcome.QUARANTINED);
  }

  private static PensionDraw draw(PensionWinning winning) {
    return new PensionDraw(ROUND, DRAW_DATE, winning);
  }

  private void record(int group, String digits) {
    jdbc.update(
        "INSERT INTO pension_record (public_id, owner_subject_id, round_no, group_no, digits,"
            + " purchased, purchased_at, created_at) VALUES (UUID_TO_BIN(UUID()), ?, ?, ?, ?, TRUE,"
            + " NOW(6), NOW(6))",
        subject,
        ROUND,
        group,
        digits);
  }

  private long publishedId() {
    return jdbc.queryForObject("SELECT published_result_id FROM pension_round", Long.class);
  }

  private long version() {
    return jdbc.queryForObject("SELECT publication_version FROM pension_round", Long.class);
  }

  private long rows(String state) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM pension_result WHERE state = ?", Long.class, state);
  }

  private long jobs(String type) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM job WHERE job_type = ?", Long.class, type);
  }

  private static void assertCode(Runnable action, ErrorCode code) {
    assertThatThrownBy(action::run)
        .isInstanceOf(BusinessException.class)
        .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(code));
  }
}
