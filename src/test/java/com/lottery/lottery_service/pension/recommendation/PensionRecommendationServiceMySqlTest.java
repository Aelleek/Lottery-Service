package com.lottery.lottery_service.pension.recommendation;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.account.MemberLogin;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.command.CommandOperationStore;
import com.lottery.lottery_service.common.command.CommandTokenCodec;
import com.lottery.lottery_service.common.job.JobProperties;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.pension.domain.PensionNumber;
import com.lottery.lottery_service.pension.record.PensionRecordStore;
import com.lottery.lottery_service.pension.round.PensionRoundStore;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import com.lottery.lottery_service.support.TestSecrets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 연금복권 추천 명령을 MySQL에서 확인한다(12 4절, T71). */
class PensionRecommendationServiceMySqlTest extends MySqlContainerSupport {

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(Instant.parse("2026-12-05T03:00:00Z"));
  private JdbcTemplate jdbc;
  private DataSourceTransactionManager tm;
  private PensionRecordStore records;
  private PensionRoundStore rounds;
  private CommandTokenCodec codec;
  private MemberLogin owner;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("pension_recommendation");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM command_operation");
    jdbc.update("DELETE FROM pension_record");
    jdbc.update("DELETE FROM pension_round");
    jdbc.update("DELETE FROM oauth_account");
    jdbc.update("DELETE FROM actor_subject");
    jdbc.update("DELETE FROM member");
    tm = new DataSourceTransactionManager(dataSource);
    owner = new AccountStore(jdbc, tm, clock).login(OAuthProvider.GOOGLE, "owner");
    jdbc.update(
        "INSERT INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at)"
            + " VALUES (345, '2026-12-03 13:00:00', '2026-12-10 08:00:00', '2026-12-10 10:05:00')");
    records = new PensionRecordStore(jdbc, clock);
    rounds =
        new PensionRoundStore(
            jdbc, tm, new JobStore(jdbc, tm, clock, new JobProperties(null, null)), clock);
    codec = new CommandTokenCodec(TestSecrets.keys(), clock);
  }

  @Test
  @DisplayName("T71(통합): 세트의 6자리 중 3조 번호가 이미 기록에 있으면 6자리를 다시 뽑아 다섯 장 모두 새 번호로 저장한다")
  void setAvoidsRecordedTicket() {
    new TransactionTemplate(tm)
        .execute(
            s -> records.register(owner.subjectId(), 345, List.of(PensionNumber.of(3, "048217"))));

    PensionRecommendationService.Recommended result =
        service(scripted(48_217, 123_456))
            .recommend(
                owner.subjectId(),
                owner.subjectPublicId(),
                codec.issue(
                    owner.subjectPublicId(), PensionRecommendationService.OPERATION, null, null),
                UUID.randomUUID(),
                345,
                PensionTicketGenerator.Mode.SET);

    assertThat(result.data().tickets())
        .extracting(PensionRecommendationService.Ticket::ticket)
        .containsExactly(
            PensionNumber.of(1, "123456"),
            PensionNumber.of(2, "123456"),
            PensionNumber.of(3, "123456"),
            PensionNumber.of(4, "123456"),
            PensionNumber.of(5, "123456"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pension_record", Long.class)).isEqualTo(6);
  }

  @Test
  @DisplayName("같은 회원의 동시 추천은 차례로 처리돼, 두 번째는 첫 번째가 저장한 번호를 피한다")
  void serializesSameMember() throws Exception {
    int[] script = {0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 0, 11, 1, 12, 2, 13, 3, 14, 4, 15};
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<PensionRecommendationService.Recommended>> futures = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        PensionRecommendationService service = service(scripted(script));
        String token =
            codec.issue(
                owner.subjectPublicId(), PensionRecommendationService.OPERATION, null, null);
        Callable<PensionRecommendationService.Recommended> call =
            () -> {
              start.await();
              return service.recommend(
                  owner.subjectId(),
                  owner.subjectPublicId(),
                  token,
                  UUID.randomUUID(),
                  345,
                  PensionTicketGenerator.Mode.SEPARATE);
            };
        futures.add(pool.submit(call));
      }
      start.countDown();
      Set<PensionNumber> all = new HashSet<>();
      for (Future<PensionRecommendationService.Recommended> f : futures) {
        f.get(60, TimeUnit.SECONDS).data().tickets().forEach(t -> all.add(t.ticket()));
      }
      assertThat(all).hasSize(10);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pension_record", Long.class))
          .isEqualTo(10);
    } finally {
      pool.shutdownNow();
    }
  }

  private PensionRecommendationService service(RandomGenerator random) {
    return new PensionRecommendationService(
        codec,
        new CommandOperationStore(jdbc, tm, clock),
        records,
        rounds,
        new PensionTicketGenerator(random),
        jdbc,
        tm,
        clock);
  }

  private static RandomGenerator scripted(int... values) {
    Deque<Integer> queue = new ArrayDeque<>();
    for (int v : values) {
      queue.add(v);
    }
    return new RandomGenerator() {
      private final int last = values[values.length - 1];

      @Override
      public long nextLong() {
        throw new UnsupportedOperationException();
      }

      @Override
      public synchronized int nextInt(int bound) {
        int value = queue.isEmpty() ? last : queue.poll();
        return value % bound;
      }
    };
  }
}
