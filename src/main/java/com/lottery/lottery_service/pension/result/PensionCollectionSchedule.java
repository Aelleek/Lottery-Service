package com.lottery.lottery_service.pension.result;

import com.lottery.lottery_service.common.time.SeoulTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;

/**
 * 연금복권 결과 수집 시각(12 6.1절). 추첨일 19:30부터 5분 간격, 22:00부터 30분 간격, 다음 날 12:00부터 1시간 간격이다. 추첨 7일 뒤에는 그만두고
 * 매일 비교에 맡긴다. 모두 초기 설정이다 [미확인].
 */
public final class PensionCollectionSchedule {

  private static final LocalTime FIRST = LocalTime.of(19, 30);
  private static final LocalTime SLOWER = LocalTime.of(22, 0);
  private static final LocalTime DEADLINE = LocalTime.NOON;
  private static final Duration GIVE_UP = Duration.ofDays(7);

  private PensionCollectionSchedule() {}

  /** 첫 수집 시각(추첨일 19:30, 서울). */
  public static Instant first(Instant drawAt) {
    return at(SeoulTime.dateOf(drawAt), FIRST);
  }

  /** 지연 알림 기준(추첨 다음 날 12:00, 서울). 이때까지 게시되지 않으면 운영자에게 알린다. */
  public static Instant deadline(Instant drawAt) {
    return at(SeoulTime.dateOf(drawAt).plusDays(1), DEADLINE);
  }

  /**
   * 다음 수집 시각.
   *
   * @return 다음 시각. 추첨 7일이 지났으면 {@code null}
   */
  public static Instant next(Instant drawAt, Instant now) {
    LocalDate drawDate = SeoulTime.dateOf(drawAt);
    Instant next;
    if (now.isBefore(at(drawDate, FIRST))) {
      next = at(drawDate, FIRST);
    } else if (now.isBefore(at(drawDate, SLOWER))) {
      next = now.plus(Duration.ofMinutes(5));
    } else if (now.isBefore(deadline(drawAt))) {
      next = now.plus(Duration.ofMinutes(30));
    } else {
      next = now.plus(Duration.ofHours(1));
    }
    return next.isAfter(drawAt.plus(GIVE_UP)) ? null : next;
  }

  private static Instant at(LocalDate date, LocalTime time) {
    return date.atTime(time).atZone(SeoulTime.ZONE).toInstant();
  }
}
