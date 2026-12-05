package com.lottery.lottery_service.pension.source;

import java.util.Optional;

/** 연금복권 외부 원천(12 10절). 운영에서는 동행복권 화면이 부르는 주소, 테스트에서는 대역이다. 네트워크 실패도 예외 대신 실패 결과로 돌려준다. */
public interface PensionSource {

  /** 발표된 모든 회차의 결과 목록을 읽는다. 실패면 {@link PensionResultListParser.Result#failed()}가 참이다. */
  PensionResultListParser.Result fetchResults();

  /** 소개 응답에서 판매 회차와 마감을 읽는다. 실패면 빈 값. */
  Optional<PensionIntroParser.NextRound> fetchIntro();
}
