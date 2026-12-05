package com.lottery.lottery_service.pension.record;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.job.JobProperties;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.config.ReleaseMode;
import com.lottery.lottery_service.pension.domain.PensionRank;
import com.lottery.lottery_service.pension.domain.PensionWinning;
import com.lottery.lottery_service.pension.result.PensionResultPublisher;
import com.lottery.lottery_service.pension.result.PensionResultQuery;
import com.lottery.lottery_service.pension.round.PensionRoundStore;
import com.lottery.lottery_service.pension.source.PensionDraw;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import com.lottery.lottery_service.support.TestSecrets;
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

/** 연금복권 내 기록 조회(쪽 나눔, cursor, 등수, 주체 경계)를 MySQL에서 확인한다(12 5절). */
class PensionRecordQueryMySqlTest extends MySqlContainerSupport {

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(Instant.parse("2026-12-05T00:00:00Z"));
  private JdbcTemplate jdbc;
  private PensionRecordQuery query;
  private PensionResultPublisher publisher;
  private long owner;
  private long other;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("pension_record_query");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM job");
    jdbc.update("DELETE FROM pension_record");
    jdbc.update("UPDATE pension_round SET published_result_id = NULL");
    jdbc.update("DELETE FROM pension_result");
    jdbc.update("DELETE FROM pension_round");
    jdbc.update("DELETE FROM oauth_account");
    jdbc.update("DELETE FROM actor_subject");
    jdbc.update("DELETE FROM member");
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    JobStore jobs = new JobStore(jdbc, tm, clock, new JobProperties(null, null));
    AccountStore accounts = new AccountStore(jdbc, tm, clock);
    owner = accounts.login(OAuthProvider.GOOGLE, "owner").subjectId();
    other = accounts.login(OAuthProvider.GOOGLE, "other").subjectId();
    round(344, "2026-11-26 13:00:00", "2026-12-03 08:00:00", "2026-12-03 10:05:00");
    round(345, "2026-12-03 13:00:00", "2026-12-10 08:00:00", "2026-12-10 10:05:00");
    query =
        new PensionRecordQuery(
            jdbc,
            new PensionRoundStore(jdbc, tm, jobs, clock),
            new PensionResultQuery(jdbc, clock),
            TestSecrets.keys(),
            clock);
    publisher = new PensionResultPublisher(jdbc, tm, jobs, clock, ReleaseMode.PUBLIC);
  }

  @Test
  @DisplayName("기본 회차는 판매 회차이고 최근 등록 순 20개씩 준다. cursor로 이어 읽으면 빠짐·겹침이 없다")
  void pagesByRecentFirst() {
    for (int i = 0; i < 25; i++) {
      record(owner, 345, 1, String.format(java.util.Locale.ROOT, "%06d", i), true);
    }
    PensionRecordQuery.Page first = query.list(owner, null, null, null);
    assertThat(first.round()).isEqualTo(345);
    assertThat(first.resultState()).isEqualTo(PensionResultQuery.State.BEFORE_DRAW);
    assertThat(first.items()).hasSize(20);
    assertThat(first.items().get(0).ticket().digits()).isEqualTo("000024");
    assertThat(first.items()).allSatisfy(i -> assertThat(i.rank()).isNull());

    PensionRecordQuery.Page second = query.list(owner, null, null, first.nextCursor());
    assertThat(second.items())
        .extracting(i -> i.ticket().digits())
        .containsExactly("000004", "000003", "000002", "000001", "000000");
    assertThat(second.nextCursor()).isNull();
  }

  @Test
  @DisplayName("다른 주체·다른 필터에 쓴 cursor와 변조한 cursor는 400이다. 다른 회원의 기록은 보이지 않는다")
  void cursorBoundToSubjectAndFilter() {
    for (int i = 0; i < 21; i++) {
      record(owner, 345, 2, String.format(java.util.Locale.ROOT, "%06d", i), true);
    }
    record(other, 345, 2, "999999", true);
    String cursor = query.list(owner, 345, null, null).nextCursor();

    assertInvalid(() -> query.list(other, 345, null, cursor));
    assertInvalid(() -> query.list(owner, 345, true, cursor));
    assertInvalid(() -> query.list(owner, 345, null, cursor + "x"));
    assertThat(query.list(owner, 345, null, null).items())
        .noneMatch(i -> i.ticket().digits().equals("999999"));
    assertThat(query.list(other, 345, null, null).items()).hasSize(1);
  }

  @Test
  @DisplayName("게시된 회차는 현재 게시본으로 등수를 계산하고, 구매 필터를 적용한다")
  void ranksAndFilters() {
    record(owner, 344, 2, "980317", true);
    record(owner, 344, 1, "000017", false);
    clock.set(Instant.parse("2026-12-03T11:00:00Z"));
    publisher.receive(
        new PensionDraw(344, LocalDate.of(2026, 12, 3), PensionWinning.of(2, "980317", "023986")));

    List<PensionRecordQuery.Item> all = query.list(owner, 344, null, null).items();
    assertThat(all)
        .extracting(PensionRecordQuery.Item::rank)
        .containsExactly(PensionRank.SIXTH, PensionRank.FIRST);
    assertThat(query.list(owner, 344, true, null).items()).hasSize(1);
  }

  private static void assertInvalid(Runnable action) {
    assertThatThrownBy(action::run)
        .isInstanceOf(BusinessException.class)
        .satisfies(
            e ->
                assertThat(((BusinessException) e).getCode())
                    .isEqualTo(ErrorCode.VALIDATION_FAILED));
  }

  private void record(long subject, int round, int group, String digits, boolean purchased) {
    jdbc.update(
        "INSERT INTO pension_record (public_id, owner_subject_id, round_no, group_no, digits,"
            + " recommended_at, purchased, purchased_at, created_at) VALUES (UUID_TO_BIN(UUID()), ?, ?,"
            + " ?, ?, ?, ?, ?, NOW(6))",
        subject,
        round,
        group,
        digits,
        purchased ? null : "2026-12-01 00:00:00",
        purchased,
        purchased ? "2026-12-01 00:00:00" : null);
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
