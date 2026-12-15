package com.lottery.lottery_service.notification;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 사고 때 외부 발송 멈춤(07 7절 2번). {@code lottery.incident.pause-delivery=true}로 다시 시작하면 결과 알림 슬롯, 수동 다시
 * 보내기, 인증 코드 발송이 제공자를 부르지 않는다. 메시지는 그대로 남고, 마지막 슬롯까지 멈춰 있으면 기존 규칙대로 HALTED가 되어 사고 뒤 수동으로 다시 보낸다.
 * 운영자 알림은 멈추지 않는다.
 */
@Slf4j
@Component
public class DeliveryPause {

  private final boolean paused;

  /** 설정으로 만든다. */
  public DeliveryPause(@Value("${lottery.incident.pause-delivery:false}") boolean paused) {
    this.paused = paused;
    if (paused) {
      log.warn("external message delivery is paused (lottery.incident.pause-delivery=true)");
    }
  }

  /** 발송을 멈췄는지. */
  public boolean paused() {
    return paused;
  }
}
