package com.lottery.lottery_service.pension;

import com.lottery.lottery_service.pension.result.PensionCollectJobHandler;
import com.lottery.lottery_service.pension.round.PensionRoundStore;
import com.lottery.lottery_service.pension.source.PensionSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 연금복권 주기 작업(12 3·6.1절). {@code lottery.worker.enabled=true}일 때만 켠다. 시각은 모두 서울 기준 초기 설정이다 [미확인].
 *
 * <ul>
 *   <li>매일 06:00과 목요일 22:10, 그리고 앱이 뜬 직후: 소개 응답으로 판매 회차를 만든다.
 *   <li>매일 06:10: 원천의 모든 회차를 게시본과 비교한다.
 *   <li>10분마다: 추첨이 하루 안팎인 회차의 첫 수집 시도를 등록한다.
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "lottery.worker", name = "enabled", havingValue = "true")
public class PensionScheduler {

  private final PensionSource source;
  private final PensionRoundStore rounds;
  private final PensionCollectJobHandler collector;

  /** 주기 작업을 만든다. */
  public PensionScheduler(
      PensionSource source, PensionRoundStore rounds, PensionCollectJobHandler collector) {
    this.source = source;
    this.rounds = rounds;
    this.collector = collector;
  }

  /** 소개 응답으로 판매 회차를 만든다. */
  @Scheduled(cron = "0 0 6 * * *", zone = "Asia/Seoul")
  @Scheduled(cron = "0 10 22 * * THU", zone = "Asia/Seoul")
  public void planNextRound() {
    source
        .fetchIntro()
        .ifPresentOrElse(
            next ->
                log.info(
                    "pension round plan round={} outcome={}", next.round(), rounds.planNext(next)),
            () -> log.warn("pension intro fetch failed"));
  }

  /** 앱이 뜬 직후 회차 계획을 한 번 돌려, 첫 배포나 정해진 시각에 내려가 있던 동안 빠진 판매 회차를 만든다. */
  @EventListener(ApplicationReadyEvent.class)
  public void catchUpOnStart() {
    try {
      planNextRound();
    } catch (RuntimeException e) {
      log.warn("pension round plan on start failed cause={}", e.getClass().getSimpleName());
    }
  }

  /** 원천의 모든 회차를 게시본과 비교한다. */
  @Scheduled(cron = "0 10 6 * * *", zone = "Asia/Seoul")
  public void compareResults() {
    collector.compareAll();
  }

  /** 추첨이 하루 안팎인 회차의 첫 수집 시도를 등록한다. */
  @Scheduled(fixedDelay = 600_000)
  public void planCollection() {
    collector.planNear();
  }
}
