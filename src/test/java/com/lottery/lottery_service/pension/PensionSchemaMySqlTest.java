package com.lottery.lottery_service.pension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.time.Instant;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 연금복권 테이블(V3)의 제약을 MySQL에서 확인한다(12 8절). */
class PensionSchemaMySqlTest extends MySqlContainerSupport {

  private static DataSource dataSource;

  private JdbcTemplate jdbc;
  private long subject;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("pension_schema");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM pension_record");
    jdbc.update("UPDATE pension_round SET published_result_id = NULL");
    jdbc.update("DELETE FROM pension_result");
    jdbc.update("DELETE FROM pension_round");
    jdbc.update("DELETE FROM oauth_account");
    jdbc.update("DELETE FROM actor_subject");
    jdbc.update("DELETE FROM member");
    subject =
        new AccountStore(
                jdbc,
                new DataSourceTransactionManager(dataSource),
                new MutableClock(Instant.parse("2026-12-05T00:00:00Z")))
            .login(OAuthProvider.GOOGLE, "pension-owner")
            .subjectId();
    jdbc.update(
        "INSERT INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at)"
            + " VALUES (344, '2026-11-26 13:00:00', '2026-12-03 08:00:00', '2026-12-03 10:05:00')");
  }

  @Test
  @DisplayName("결과는 조 1~5, 숫자 6글자, 1등과 보너스가 달라야 하고, 회차·revision이 유일하다. 앞자리 0을 지킨다")
  void resultConstraints() {
    result(1, 2, "980317", "023986");
    assertThat(
            jdbc.queryForObject(
                "SELECT bonus_digits FROM pension_result WHERE revision = 1", String.class))
        .isEqualTo("023986");
    assertThatThrownBy(() -> result(1, 2, "111111", "222222"))
        .isInstanceOf(DuplicateKeyException.class);
    assertViolates(() -> result(2, 6, "111111", "222222"), "ck_pension_result_1");
    assertViolates(() -> result(3, 1, "11111a", "222222"), "ck_pension_result_2");
    assertViolates(() -> result(4, 1, "12345", "222222"), "ck_pension_result_2");
    assertViolates(() -> result(5, 1, "333333", "333333"), "ck_pension_result_4");
  }

  @Test
  @DisplayName("게시 결과는 같은 회차의 결과만 가리킬 수 있다")
  void publishedResultBelongsToRound() {
    long id = result(1, 2, "980317", "023986");
    jdbc.update(
        "INSERT INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at)"
            + " VALUES (345, '2026-12-03 13:00:00', '2026-12-10 08:00:00', '2026-12-10 10:05:00')");

    jdbc.update("UPDATE pension_round SET published_result_id = ? WHERE round_no = 344", id);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE pension_round SET published_result_id = ? WHERE round_no = 345", id))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @DisplayName("기록은 같은 주체·회차·조·6자리가 한 행이고, 추천 시각이나 구매 표시 중 하나가 있어야 한다")
  void recordConstraints() {
    record(1, "048217", true, false);
    record(2, "048217", false, true);
    assertThatThrownBy(() -> record(1, "048217", false, true))
        .isInstanceOf(DuplicateKeyException.class);
    assertViolates(() -> record(3, "048217", false, false), "ck_pension_record_4");
    assertViolates(() -> record(0, "048217", true, false), "ck_pension_record_0");
    assertViolates(() -> record(4, "04821", true, false), "ck_pension_record_1");
  }

  private static void assertViolates(Runnable insert, String constraint) {
    assertThatThrownBy(insert::run)
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining(constraint);
  }

  private long result(int revision, int group, String first, String bonus) {
    jdbc.update(
        "INSERT INTO pension_result (public_id, round_no, revision, first_group, first_digits,"
            + " bonus_digits, draw_date, state, fetched_at) VALUES (UUID_TO_BIN(UUID()), 344, ?, ?,"
            + " ?, ?, '2026-12-03', 'VERIFIED', NOW(6))",
        revision,
        group,
        first,
        bonus);
    return jdbc.queryForObject("SELECT MAX(id) FROM pension_result", Long.class);
  }

  private void record(int group, String digits, boolean recommended, boolean purchased) {
    jdbc.update(
        "INSERT INTO pension_record (public_id, owner_subject_id, round_no, group_no, digits,"
            + " recommended_at, purchased, purchased_at, created_at) VALUES (UUID_TO_BIN(UUID()), ?,"
            + " 344, ?, ?, ?, ?, ?, NOW(6))",
        subject,
        group,
        digits,
        recommended ? "2026-12-01 00:00:00" : null,
        purchased,
        purchased ? "2026-12-01 00:00:00" : null);
  }
}
