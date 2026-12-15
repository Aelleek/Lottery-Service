package com.lottery.lottery_service.result.source;

import static com.lottery.lottery_service.common.db.DbValues.utc;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.time.SeoulTime;
import com.lottery.lottery_service.result.publish.ReceiveOutcome;
import com.lottery.lottery_service.result.publish.ResultPublisher;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 과거 회차 결과를 결과 API에서 받아 게시 경로로 넣는다(Q21, 02 2.2 생성 필터 1). 응답 하나에 주변 최대 10회차가 들어 있어 남은 회차 중 가장 앞 회차를
 * 요청하고, 받은 회차를 모두 처리한다. 호출 사이에는 간격(기본 1초)을 둔다. 회차 일정 행이 없으면 응답의 추첨일과 02 1절 기본 일정(토요일 20:00 마감, 일요일
 * 06:00 개시)으로 봉인된 행을 만든다. 추첨 시각은 지금 공식 시각(20:35)으로 둔다. 이미 게시된 회차는 게시 경로가 같으면 그대로 두고 다르면 격리한다.
 */
@Slf4j
@Component
public class ResultBackfill {

  /**
   * 이만큼 연달아 호출해도 넣은 회차가 하나도 없으면(미발표, 응답 오류, 처리 실패 모두) 남은 회차를 STOPPED로 두고 멈춘다. 결과 API가 계속 실패할 때 더
   * 부르지 않으려는 것이다.
   */
  static final int MAX_EMPTY_CALLS = 5;

  private static final LocalTime SALES_OPEN = LocalTime.of(6, 0);
  private static final LocalTime SALES_CLOSE = LocalTime.of(20, 0);
  private static final LocalTime DRAW = LocalTime.of(20, 35);

  private final DrawSource source;
  private final ResultPublisher publisher;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final Duration interval;

  /** 채우기를 만든다. */
  public ResultBackfill(
      DrawSource source,
      ResultPublisher publisher,
      JdbcTemplate jdbc,
      Clock clock,
      @Value("${lottery.result.backfill-interval:1s}") Duration interval) {
    this.source = source;
    this.publisher = publisher;
    this.jdbc = jdbc;
    this.clock = clock;
    this.interval = interval;
  }

  /**
   * 회차 범위를 채운다.
   *
   * @param from 첫 회차(포함)
   * @param to 마지막 회차(포함)
   */
  public Report run(int from, int to) throws InterruptedException {
    NavigableSet<Integer> remaining = new TreeSet<>();
    for (int r = from; r <= to; r++) {
      remaining.add(r);
    }
    Map<ReceiveOutcome, Integer> outcomes = new EnumMap<>(ReceiveOutcome.class);
    List<Failure> failures = new ArrayList<>();
    int calls = 0;
    int emptyCalls = 0;
    while (!remaining.isEmpty()) {
      if (emptyCalls >= MAX_EMPTY_CALLS) {
        for (int r : remaining) {
          failures.add(new Failure(r, "STOPPED"));
        }
        break;
      }
      int requested = remaining.first();
      if (calls > 0 && !interval.isZero()) {
        Thread.sleep(interval.toMillis());
      }
      calls++;
      DrawResponseParser.Listing listing = source.fetchAround(requested);
      boolean any = false;
      for (DrawResponseParser.ListedDraw listed : listing.draws()) {
        if (!remaining.remove(listed.roundNo())) {
          continue;
        }
        String failure = handle(listed, outcomes);
        if (failure == null) {
          any = true;
        } else {
          failures.add(new Failure(listed.roundNo(), failure));
        }
      }
      if (remaining.remove(requested)) {
        failures.add(
            new Failure(
                requested,
                listing.invalidReason() != null ? listing.invalidReason() : "NOT_ANNOUNCED"));
      }
      emptyCalls = any ? 0 : emptyCalls + 1;
    }
    failures.sort((a, b) -> Integer.compare(a.roundNo(), b.roundNo()));
    Report report = new Report(calls, Map.copyOf(outcomes), List.copyOf(failures));
    log.info(
        "result backfill finished calls={} outcomes={} failed={}",
        calls,
        outcomes,
        failures.size());
    return report;
  }

  private String handle(DrawResponseParser.ListedDraw listed, Map<ReceiveOutcome, Integer> out) {
    if (!(listed.parsed() instanceof ParsedDraw.Valid valid)) {
      return listed.parsed() instanceof ParsedDraw.Invalid invalid
          ? invalid.reason()
          : "NOT_ANNOUNCED";
    }
    if (!roundExists(listed.roundNo())) {
      if (listed.drawDate() == null) {
        return "DATE";
      }
      if (!registerPastRound(listed.roundNo(), listed.drawDate())) {
        return "NOT_PAST";
      }
    }
    try {
      out.merge(publisher.receive(valid.draw()), 1, Integer::sum);
      return null;
    } catch (BusinessException e) {
      return e.getCode().name();
    }
  }

  private boolean roundExists(int roundNo) {
    Integer n =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM lotto_round WHERE round_no = ?", Integer.class, roundNo);
    return n != null && n > 0;
  }

  private boolean registerPastRound(int roundNo, LocalDate drawDate) {
    Instant drawAt = drawDate.atTime(DRAW).atZone(SeoulTime.ZONE).toInstant();
    if (!drawAt.isBefore(clock.instant())) {
      return false;
    }
    Instant close = drawDate.atTime(SALES_CLOSE).atZone(SeoulTime.ZONE).toInstant();
    Instant open = drawDate.minusDays(6).atTime(SALES_OPEN).atZone(SeoulTime.ZONE).toInstant();
    jdbc.update(
        "INSERT INTO lotto_round (round_no, sales_open_at, sales_close_at, draw_at,"
            + " schedule_version, cutoff_state, cutoff_sealed_at, cutoff_close_at)"
            + " VALUES (?, ?, ?, ?, 1, 'SEALED', ?, ?) ON DUPLICATE KEY UPDATE round_no = round_no",
        roundNo,
        utc(open),
        utc(close),
        utc(drawAt),
        utc(clock.instant()),
        utc(close));
    return true;
  }

  /**
   * 채우기 결과.
   *
   * @param calls 결과 API 호출 수
   * @param outcomes 게시 처리 결과별 회차 수
   * @param failures 넣지 못한 회차와 사유(번호는 담지 않는다)
   */
  public record Report(int calls, Map<ReceiveOutcome, Integer> outcomes, List<Failure> failures) {

    /** 모든 회차를 문제없이 넣었는지. 격리된 회차가 있으면 아니다. */
    public boolean clean() {
      return failures.isEmpty()
          && outcomes.getOrDefault(ReceiveOutcome.QUARANTINED, 0) == 0
          && outcomes.getOrDefault(ReceiveOutcome.ALREADY_QUARANTINED, 0) == 0;
    }
  }

  /**
   * 넣지 못한 회차.
   *
   * @param roundNo 회차
   * @param reason 사유 코드
   */
  public record Failure(int roundNo, String reason) {}
}
