package com.lottery.lottery_service.pension.result;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PensionCollectionScheduleTest {

  private static final Instant DRAW = Instant.parse("2026-12-10T10:05:00Z");

  @Test
  @DisplayName("추첨일 19:30부터 5분, 22:00부터 30분, 다음 날 12:00부터 1시간 간격이고 7일 뒤에는 그만둔다")
  void spacing() {
    assertThat(PensionCollectionSchedule.first(DRAW))
        .isEqualTo(Instant.parse("2026-12-10T10:30:00Z"));
    assertThat(PensionCollectionSchedule.deadline(DRAW))
        .isEqualTo(Instant.parse("2026-12-11T03:00:00Z"));
    assertThat(PensionCollectionSchedule.next(DRAW, Instant.parse("2026-12-10T10:00:00Z")))
        .isEqualTo(Instant.parse("2026-12-10T10:30:00Z"));
    assertThat(PensionCollectionSchedule.next(DRAW, Instant.parse("2026-12-10T10:30:00Z")))
        .isEqualTo(Instant.parse("2026-12-10T10:35:00Z"));
    assertThat(PensionCollectionSchedule.next(DRAW, Instant.parse("2026-12-10T12:59:00Z")))
        .isEqualTo(Instant.parse("2026-12-10T13:04:00Z"));
    assertThat(PensionCollectionSchedule.next(DRAW, Instant.parse("2026-12-10T13:00:00Z")))
        .isEqualTo(Instant.parse("2026-12-10T13:30:00Z"));
    assertThat(PensionCollectionSchedule.next(DRAW, Instant.parse("2026-12-11T03:00:00Z")))
        .isEqualTo(Instant.parse("2026-12-11T04:00:00Z"));
    assertThat(PensionCollectionSchedule.next(DRAW, Instant.parse("2026-12-17T09:30:00Z")))
        .isNull();
  }
}
