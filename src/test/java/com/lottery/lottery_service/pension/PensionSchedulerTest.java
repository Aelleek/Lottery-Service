package com.lottery.lottery_service.pension;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lottery.lottery_service.pension.result.PensionCollectJobHandler;
import com.lottery.lottery_service.pension.round.PensionRoundStore;
import com.lottery.lottery_service.pension.source.PensionIntroParser.NextRound;
import com.lottery.lottery_service.pension.source.PensionSource;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 연금복권 주기 작업이 맞는 일을 부르는지 본다(12 3·6.1절). */
class PensionSchedulerTest {

  private final PensionSource source = mock(PensionSource.class);
  private final PensionRoundStore rounds = mock(PensionRoundStore.class);
  private final PensionCollectJobHandler collector = mock(PensionCollectJobHandler.class);
  private final PensionScheduler scheduler = new PensionScheduler(source, rounds, collector);

  @Test
  @DisplayName("회차 계획은 소개 응답의 다음 회차로 행을 만들고, 응답이 없으면 아무것도 만들지 않는다")
  void plansNextRoundFromIntro() {
    NextRound next = new NextRound(345, Instant.parse("2026-12-10T08:00:00Z"));
    when(source.fetchIntro()).thenReturn(Optional.of(next));
    scheduler.planNextRound();
    verify(rounds).planNext(next);
    verifyNoInteractions(collector);

    PensionRoundStore other = mock(PensionRoundStore.class);
    PensionSource failing = mock(PensionSource.class);
    when(failing.fetchIntro()).thenReturn(Optional.empty());
    new PensionScheduler(failing, other, collector).planNextRound();
    verify(other, never()).planNext(any());
  }

  @Test
  @DisplayName("앱이 뜬 직후에도 회차 계획을 한 번 돌리고, 실패해도 시작을 막지 않는다")
  void catchesUpOnStart() {
    NextRound next = new NextRound(345, Instant.parse("2026-12-10T08:00:00Z"));
    when(source.fetchIntro()).thenReturn(Optional.of(next));
    scheduler.catchUpOnStart();
    verify(rounds).planNext(next);

    PensionRoundStore failingStore = mock(PensionRoundStore.class);
    when(failingStore.planNext(any())).thenThrow(new IllegalStateException("db down"));
    new PensionScheduler(source, failingStore, collector).catchUpOnStart();
    verify(failingStore).planNext(next);
  }

  @Test
  @DisplayName("전체 비교와 수집 계획은 각각 compareAll과 planNear만 부른다")
  void compareAndPlanCollection() {
    scheduler.compareResults();
    verify(collector).compareAll();
    verify(collector, never()).planNear();

    PensionCollectJobHandler other = mock(PensionCollectJobHandler.class);
    new PensionScheduler(source, rounds, other).planCollection();
    verify(other).planNear();
    verify(other, never()).compareAll();
    verifyNoInteractions(rounds);
  }
}
