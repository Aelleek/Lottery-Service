package com.lottery.lottery_service.common.job;

import java.time.Instant;

/** job 처리 한 걸음의 결과. */
public sealed interface JobStep {

  /**
   * 일부를 처리했다. 진행 위치를 저장하고 이어서 처리한다.
   *
   * @param cursorJson 다음 걸음에 넘길 진행 위치 JSON
   */
  record Continue(String cursorJson) implements JobStep {}

  /** 모두 처리했다. */
  record Done() implements JobStep {}

  /**
   * 지금은 끝낼 수 없어 정한 시각에 다시 시도한다. 시도 상한을 세지 않는다. 처리기가 스스로 다시 시도 간격과 기한을 정할 때 쓴다.
   *
   * @param at 다시 시도할 시각
   * @param errorCode job에 남길 사유 코드
   * @param cursorJson 다음 시도에 넘길 진행 위치 JSON
   */
  record RetryAt(Instant at, String errorCode, String cursorJson) implements JobStep {}

  /**
   * 더 시도하지 않고 DEAD로 끝낸다. 운영자 알림 job이 남는다.
   *
   * @param errorCode job에 남길 사유 코드
   */
  record Dead(String errorCode) implements JobStep {}
}
