package com.lottery.lottery_service.pension.round;

import static com.lottery.lottery_service.common.db.DbValues.instant;
import static com.lottery.lottery_service.common.db.DbValues.utc;

import com.lottery.lottery_service.common.db.RetryingTransactionTemplate;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.common.time.SeoulTime;
import com.lottery.lottery_service.pension.source.PensionDraw;
import com.lottery.lottery_service.pension.source.PensionIntroParser.NextRound;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 연금복권 회차 일정(12 3절). 소개 응답으로 다음 회차를 만들고, 결과 목록으로 행이 없는 지난 회차를 채운다. 시각은 모두 초기 설정이다 [미확인].
 *
 * <ul>
 *   <li>추첨 예정은 마감일 19:05, 판매 개시는 직전 회차 마감일 22:00(서울)이다.
 *   <li>새 회차 번호가 마지막 회차 + 1이 아니면 만들지 않고 운영자 알림을 하루 1건 보낸다.
 *   <li>마감이 직전 회차 마감 + 7일이 아니어도 공식 값으로 만들되 운영자 알림을 1건 보낸다.
 * </ul>
 */
@Component
public class PensionRoundStore {

  /** 추첨 예정 시각(서울). */
  public static final LocalTime DRAW_TIME = LocalTime.of(19, 5);

  /** 다음 회차 판매 개시 시각(서울). */
  public static final LocalTime REOPEN_TIME = LocalTime.of(22, 0);

  /** 판매 마감 기본 시각(서울). 지난 회차를 채울 때 쓴다. */
  public static final LocalTime CLOSE_TIME = LocalTime.of(17, 0);

  /** 지난 회차를 채우는 한 트랜잭션의 회차 수. */
  static final int BACKFILL_BATCH = 50;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final JobStore jobs;
  private final Clock clock;

  /** 저장소를 만든다. */
  public PensionRoundStore(
      JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager,
      JobStore jobs,
      Clock clock) {
    this.jdbc = jdbc;
    this.tx = new RetryingTransactionTemplate(transactionManager);
    this.jobs = jobs;
    this.clock = clock;
  }

  /** 소개 응답이 알려 준 판매 회차의 행을 만든다. */
  public PlanOutcome planNext(NextRound next) {
    return tx.execute(
        status -> {
          List<Map<String, Object>> last =
              jdbc.queryForList(
                  "SELECT round_no, sales_close_at FROM pension_round"
                      + " ORDER BY round_no DESC LIMIT 1 FOR UPDATE");
          if (!last.isEmpty()
              && ((Number) last.get(0).get("round_no")).intValue() >= next.round()) {
            return PlanOutcome.EXISTS;
          }
          Instant previousClose =
              last.isEmpty()
                  ? next.salesCloseAt().minus(Duration.ofDays(7))
                  : instant((LocalDateTime) last.get(0).get("sales_close_at"));
          if (!last.isEmpty()
              && ((Number) last.get(0).get("round_no")).intValue() + 1 != next.round()) {
            jobs.enqueue(
                JobStore.OPERATOR_ALERT,
                "pension-round-gap:" + SeoulTime.today(clock),
                "{\"kind\":\"PENSION_ROUND_GAP\",\"lastRound\":"
                    + last.get(0).get("round_no")
                    + ",\"nextRound\":"
                    + next.round()
                    + "}",
                clock.instant());
            return PlanOutcome.GAP;
          }
          LocalDate closeDate = SeoulTime.dateOf(next.salesCloseAt());
          Instant open = at(SeoulTime.dateOf(previousClose), REOPEN_TIME);
          if (!open.isBefore(next.salesCloseAt())) {
            jobs.enqueue(
                JobStore.OPERATOR_ALERT,
                "pension-round-invalid:" + next.round(),
                "{\"kind\":\"PENSION_ROUND_IRREGULAR\",\"roundNo\":" + next.round() + "}",
                clock.instant());
            return PlanOutcome.INVALID;
          }
          if (insert(next.round(), open, next.salesCloseAt(), at(closeDate, DRAW_TIME)) == 0) {
            // 빈 테이블은 잠글 행이 없어 동시에 만든 쪽이 먼저 넣었을 수 있다.
            return PlanOutcome.EXISTS;
          }
          if (!last.isEmpty()
              && !next.salesCloseAt().equals(previousClose.plus(Duration.ofDays(7)))) {
            jobs.enqueue(
                JobStore.OPERATOR_ALERT,
                "pension-round-irregular:" + next.round(),
                "{\"kind\":\"PENSION_ROUND_IRREGULAR\",\"roundNo\":" + next.round() + "}",
                clock.instant());
            return PlanOutcome.CREATED_IRREGULAR;
          }
          return PlanOutcome.CREATED;
        });
  }

  /**
   * 결과 목록에 있지만 행이 없는 지난 회차를 만든다. 판매 개시·마감은 추첨일로 계산한 기본값(전 주 목 22:00, 그 주 목 17:00)이다. {@value
   * #BACKFILL_BATCH}회차씩 짧은 트랜잭션으로 넣는다.
   *
   * @return 새로 만든 회차 수
   */
  public int backfill(List<PensionDraw> draws) {
    Set<Integer> existing =
        new HashSet<>(jdbc.queryForList("SELECT round_no FROM pension_round", Integer.class));
    List<PensionDraw> missing = new ArrayList<>();
    for (PensionDraw draw : draws) {
      if (!existing.contains(draw.round())) {
        missing.add(draw);
      }
    }
    int created = 0;
    for (int from = 0; from < missing.size(); from += BACKFILL_BATCH) {
      List<PensionDraw> batch =
          missing.subList(from, Math.min(missing.size(), from + BACKFILL_BATCH));
      Integer inserted =
          tx.execute(
              status -> {
                int count = 0;
                for (PensionDraw draw : batch) {
                  count +=
                      jdbc.update(
                          "INSERT IGNORE INTO pension_round (round_no, sales_open_at, sales_close_at,"
                              + " draw_at) VALUES (?, ?, ?, ?)",
                          draw.round(),
                          utc(at(draw.drawDate().minusDays(7), REOPEN_TIME)),
                          utc(at(draw.drawDate(), CLOSE_TIME)),
                          utc(at(draw.drawDate(), DRAW_TIME)));
                }
                return count;
              });
      created += inserted == null ? 0 : inserted;
    }
    return created;
  }

  /**
   * 지금의 판매 회차(12 3절). 판매 개시 ≤ 지금 < 판매 마감인 회차가 판매 회차다. 마감 뒤 다음 개시 전에는 방금 마감한 회차를 주고 추천을 막는다.
   *
   * @return 판매가 시작된 회차가 하나도 없으면 빈 값
   */
  public Optional<Context> context(Instant now) {
    List<Map<String, Object>> opened =
        jdbc.queryForList(
            "SELECT round_no, sales_close_at FROM pension_round WHERE sales_open_at <= ?"
                + " ORDER BY round_no DESC LIMIT 1",
            utc(now));
    if (opened.isEmpty()) {
      return Optional.empty();
    }
    int round = ((Number) opened.get(0).get("round_no")).intValue();
    Instant close = instant((LocalDateTime) opened.get(0).get("sales_close_at"));
    if (now.isBefore(close)) {
      return Optional.of(new Context(round, close, true, null));
    }
    List<LocalDateTime> next =
        jdbc.queryForList(
            "SELECT sales_open_at FROM pension_round WHERE round_no = ?",
            LocalDateTime.class,
            round + 1);
    return Optional.of(
        new Context(round, close, false, next.isEmpty() ? null : instant(next.get(0))));
  }

  /**
   * 판매 회차 상태.
   *
   * @param currentRound 판매 회차(마감 구간이면 방금 마감한 회차)
   * @param salesCloseAt 그 회차의 판매 마감
   * @param recommendationOpen 새 추천을 받는지
   * @param nextOpenAt 마감 구간이고 다음 회차 일정이 있으면 그 판매 개시 시각
   */
  public record Context(
      int currentRound, Instant salesCloseAt, boolean recommendationOpen, Instant nextOpenAt) {}

  private int insert(int round, Instant open, Instant close, Instant drawAt) {
    return jdbc.update(
        "INSERT IGNORE INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at)"
            + " VALUES (?, ?, ?, ?)",
        round,
        utc(open),
        utc(close),
        utc(drawAt));
  }

  private static Instant at(LocalDate date, LocalTime time) {
    return date.atTime(time).atZone(SeoulTime.ZONE).toInstant();
  }

  /** 다음 회차 만들기 결과. */
  public enum PlanOutcome {
    /** 만들었다. */
    CREATED,
    /** 만들었지만 마감이 직전 + 7일이 아니어서 운영자에게 알렸다. */
    CREATED_IRREGULAR,
    /** 이미 있다. */
    EXISTS,
    /** 마지막 회차 + 1이 아니어서 만들지 않고 운영자에게 알렸다(하루 1건). */
    GAP,
    /** 마감이 판매 개시보다 늦지 않아 만들지 않고 운영자에게 알렸다. */
    INVALID
  }
}
