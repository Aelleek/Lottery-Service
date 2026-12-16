package com.lottery.lottery_service.pension.domain;

import java.util.regex.Pattern;

/**
 * 연금복권 번호 한 장(12 1.1절). 조(1~5)와 6자리 숫자다. 앞자리 0도 번호의 일부라서 6자리는 문자열로 둔다. 예: {@code 3조 048217}.
 *
 * @param group 조(1~5)
 * @param digits 6자리 숫자 문자열(000000~999999)
 */
public record PensionNumber(int group, String digits) {

  /** 가장 작은 조. */
  public static final int MIN_GROUP = 1;

  /** 가장 큰 조. */
  public static final int MAX_GROUP = 5;

  private static final Pattern DIGITS = Pattern.compile("^[0-9]{6}$");

  /** 조가 1~5가 아니거나 6자리가 숫자 6글자가 아니면 {@link InvalidPensionNumberException}. */
  public PensionNumber {
    if (group < MIN_GROUP || group > MAX_GROUP) {
      throw new InvalidPensionNumberException("조는 1~5여야 합니다.");
    }
    requireDigits(digits);
  }

  /** 조와 6자리로 만든다. */
  public static PensionNumber of(int group, String digits) {
    return new PensionNumber(group, digits);
  }

  /**
   * 6자리 숫자 문자열인지 확인한다.
   *
   * @throws InvalidPensionNumberException 숫자 6글자가 아니면
   */
  public static String requireDigits(String digits) {
    if (digits == null || !DIGITS.matcher(digits).matches()) {
      throw new InvalidPensionNumberException("번호는 숫자 6자리여야 합니다.");
    }
    return digits;
  }

  @Override
  public String toString() {
    return group + "조 " + digits;
  }
}
