package com.lottery.lottery_service.pension.domain;

/** 연금복권 번호 형식이 맞지 않을 때. 메시지에는 입력 원문을 넣지 않는다. */
public class InvalidPensionNumberException extends IllegalArgumentException {

  private static final long serialVersionUID = 1L;

  /** 사유로 만든다. */
  public InvalidPensionNumberException(String message) {
    super(message);
  }
}
