package com.lottery.lottery_service.pension.record;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.pension.domain.PensionNumber;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 연금복권 구매 등록·취소와 추천 저장을 MySQL에서 확인한다(12 5절, T72, T73). */
class PensionRecordStoreMySqlTest extends MySqlContainerSupport {

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(Instant.parse("2026-12-05T03:00:00Z"));
  private JdbcTemplate jdbc;
  private TransactionTemplate tx;
  private PensionRecordStore store;
  private long owner;
  private long other;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("pension_record");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM pension_record");
    jdbc.update("DELETE FROM pension_round");
    jdbc.update("DELETE FROM oauth_account");
    jdbc.update("DELETE FROM actor_subject");
    jdbc.update("DELETE FROM member");
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    tx = new TransactionTemplate(tm);
    AccountStore accounts = new AccountStore(jdbc, tm, clock);
    owner = accounts.login(OAuthProvider.GOOGLE, "owner").subjectId();
    other = accounts.login(OAuthProvider.GOOGLE, "other").subjectId();
    round(344, "2026-11-26 13:00:00", "2026-12-03 08:00:00", "2026-12-03 10:05:00");
    round(345, "2026-12-03 13:00:00", "2026-12-10 08:00:00", "2026-12-10 10:05:00");
    round(346, "2026-12-10 13:00:00", "2026-12-17 08:00:00", "2026-12-17 10:05:00");
    store = new PensionRecordStore(jdbc, clock);
  }

  @Test
  @DisplayName("T73: 행이 없는 미래 회차와 판매 시작 전 회차는 422, 지난 회차는 등록된다. 같은 번호를 두 번 넣으면 기록 1개, 두 번째는 이미 등록")
  void registersOnlyOpenedRounds() {
    assertCode(() -> register(347, PensionNumber.of(1, "000001")), ErrorCode.ROUND_NOT_OPEN);
    assertCode(() -> register(346, PensionNumber.of(1, "000001")), ErrorCode.ROUND_NOT_OPEN);

    List<PensionRecordStore.Item> first =
        register(344, PensionNumber.of(2, "980317"), PensionNumber.of(2, "980317"));
    assertThat(first).hasSize(1);
    assertThat(first.get(0).outcome()).isEqualTo(PensionRecordStore.Outcome.CREATED);
    assertThat(register(344, PensionNumber.of(2, "980317")).get(0).outcome())
        .isEqualTo(PensionRecordStore.Outcome.ALREADY_REGISTERED);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pension_record", Long.class)).isEqualTo(1);
  }

  @Test
  @DisplayName("T72: 추천받아 구매 등록한 번호를 취소하면 구매 표시만 풀리고, 직접 등록한 번호는 행을 지우고, 추천만 받은 번호는 취소할 수 없다")
  void cancelsByOrigin() {
    List<UUID> recommended =
        tx.execute(
            s ->
                store.saveRecommended(
                    owner,
                    345,
                    List.of(PensionNumber.of(1, "123456"), PensionNumber.of(2, "123456"))));
    PensionRecordStore.Item converted = register(345, PensionNumber.of(1, "123456")).get(0);
    assertThat(converted.outcome()).isEqualTo(PensionRecordStore.Outcome.CONVERTED);
    assertThat(converted.recordId()).isEqualTo(recommended.get(0));
    PensionRecordStore.Item direct = register(345, PensionNumber.of(5, "000001")).get(0);

    PensionRecordStore.CancelOutcome unmarked = cancel(owner, recommended.get(0), 1);
    assertThat(unmarked.recordDeleted()).isFalse();
    assertThat(purchased(recommended.get(0))).isFalse();

    assertThat(cancel(owner, direct.recordId(), 0).recordDeleted()).isTrue();
    assertThat(exists(direct.recordId())).isFalse();

    assertCode(() -> cancel(owner, recommended.get(1), 0), ErrorCode.VERSION_CONFLICT);
    assertThat(exists(recommended.get(1))).isTrue();
  }

  @Test
  @DisplayName("다른 회원의 기록 취소는 404이고 바뀌지 않는다. 버전이 다르면 409이고 현재 버전을 준다")
  void cancelGuards() {
    PensionRecordStore.Item item = register(345, PensionNumber.of(3, "777777")).get(0);

    assertCode(() -> cancel(other, item.recordId(), 0), ErrorCode.NOT_FOUND);
    assertCode(() -> cancel(owner, item.recordId(), 3), ErrorCode.VERSION_CONFLICT);
    assertThat(exists(item.recordId())).isTrue();
    Set<PensionNumber> mine = tx.execute(s -> store.taken(owner, 345));
    Set<PensionNumber> theirs = tx.execute(s -> store.taken(other, 345));
    assertThat(mine).containsExactly(PensionNumber.of(3, "777777"));
    assertThat(theirs).isEmpty();
  }

  @Test
  @DisplayName("한 번에 0장이나 51장은 받지 않고, 50장은 받는다")
  void limitsTicketCount() {
    assertCode(
        () -> tx.execute(s -> store.register(owner, 345, List.of())), ErrorCode.VALIDATION_FAILED);
    assertCode(
        () ->
            tx.execute(
                s ->
                    store.register(
                        owner, 345, Collections.nCopies(51, PensionNumber.of(1, "000001")))),
        ErrorCode.VALIDATION_FAILED);

    List<PensionNumber> fifty = new ArrayList<>();
    for (int n = 0; n < 50; n++) {
      fifty.add(PensionNumber.of(1 + n % 5, String.format(Locale.ROOT, "%06d", n)));
    }
    List<PensionRecordStore.Item> saved = tx.execute(s -> store.register(owner, 345, fifty));
    assertThat(saved).hasSize(50);
  }

  @Test
  @DisplayName("같은 번호를 동시에 등록해도 기록은 1개이고, 늦은 쪽은 이미 등록이다")
  void concurrentSameTicket() throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<PensionRecordStore.Outcome>> futures = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return register(345, PensionNumber.of(4, "424242")).get(0).outcome();
                }));
      }
      start.countDown();
      List<PensionRecordStore.Outcome> outcomes = new ArrayList<>();
      for (Future<PensionRecordStore.Outcome> f : futures) {
        outcomes.add(f.get(60, TimeUnit.SECONDS));
      }
      assertThat(outcomes)
          .containsExactlyInAnyOrder(
              PensionRecordStore.Outcome.CREATED, PensionRecordStore.Outcome.ALREADY_REGISTERED);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pension_record", Long.class))
          .isEqualTo(1);
    } finally {
      pool.shutdownNow();
    }
  }

  private List<PensionRecordStore.Item> register(int round, PensionNumber... tickets) {
    return tx.execute(s -> store.register(owner, round, List.of(tickets)));
  }

  private PensionRecordStore.CancelOutcome cancel(long subject, UUID id, long version) {
    return tx.execute(s -> store.cancel(subject, id, version));
  }

  private boolean purchased(UUID id) {
    return jdbc.queryForObject(
        "SELECT purchased FROM pension_record WHERE public_id = UUID_TO_BIN(?)",
        Boolean.class,
        id.toString());
  }

  private boolean exists(UUID id) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM pension_record WHERE public_id = UUID_TO_BIN(?)",
            Long.class,
            id.toString())
        > 0;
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

  private static void assertCode(Supplier<?> action, ErrorCode code) {
    assertThatThrownBy(action::get)
        .isInstanceOf(BusinessException.class)
        .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(code));
  }
}
