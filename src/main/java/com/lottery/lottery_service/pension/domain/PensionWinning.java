package com.lottery.lottery_service.pension.domain;

/**
 * 한 회차의 당첨 번호(12 1.2절). 1등 번호(조와 6자리)와 보너스 6자리다. 두 6자리는 늘 다르다(보너스가 같게 나오면 끝자리를 다시 뽑는다).
 *
 * @param first 1등 번호
 * @param bonusDigits 보너스 6자리
 */
public record PensionWinning(PensionNumber first, String bonusDigits) {

  /** 보너스가 6자리가 아니거나 1등 6자리와 같으면 {@link InvalidPensionNumberException}. */
  public PensionWinning {
    if (first == null) {
      throw new InvalidPensionNumberException("1등 번호가 필요합니다.");
    }
    PensionNumber.requireDigits(bonusDigits);
    if (bonusDigits.equals(first.digits())) {
      throw new InvalidPensionNumberException("보너스 번호는 1등 번호와 달라야 합니다.");
    }
  }

  /** 1등 조, 1등 6자리, 보너스 6자리로 만든다. */
  public static PensionWinning of(int group, String digits, String bonusDigits) {
    return new PensionWinning(PensionNumber.of(group, digits), bonusDigits);
  }

  /**
   * 한 장의 등수(12 1.3절). 여러 등수에 해당하면 가장 높은 하나다. 높은 순서는 1등, 2등, 보너스, 3등~7등이다.
   *
   * <pre>
   * 조와 6자리가 모두 같음 → 1등, 6자리만 같음 → 2등, 보너스 6자리와 같음 → 보너스,
   * 1등 6자리와 오른쪽 끝부터 연속으로 k자리(1~5)가 같음 → (8 - k)등, 그 밖 → 낙첨
   * </pre>
   */
  public PensionRank rank(PensionNumber ticket) {
    if (ticket.digits().equals(first.digits())) {
      return ticket.group() == first.group() ? PensionRank.FIRST : PensionRank.SECOND;
    }
    if (ticket.digits().equals(bonusDigits)) {
      return PensionRank.BONUS;
    }
    int same = 0;
    while (same < 6 && ticket.digits().charAt(5 - same) == first.digits().charAt(5 - same)) {
      same++;
    }
    return PensionRank.bySuffix(same);
  }
}
