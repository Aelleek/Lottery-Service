package com.lottery.lottery_service.pension.domain;

/** 연금복권 등수(12 1.3절). 선언 순서가 높은 순서다. 당첨금은 1장 기준 세전 공식 값이고 표시용이다(D-021). */
public enum PensionRank {
  /** 조와 6자리가 모두 1등 번호와 같음. 월 700만 원 × 20년. */
  FIRST("1등", "월 700만 원 × 20년"),
  /** 6자리가 1등 번호와 같고 조가 다름. 월 100만 원 × 10년. */
  SECOND("2등", "월 100만 원 × 10년"),
  /** 6자리가 보너스 번호와 같음(조 무관). 월 100만 원 × 10년. */
  BONUS("보너스", "월 100만 원 × 10년"),
  /** 끝 5자리까지 같음. */
  THIRD("3등", "100만 원"),
  /** 끝 4자리까지 같음. */
  FOURTH("4등", "10만 원"),
  /** 끝 3자리까지 같음. */
  FIFTH("5등", "5만 원"),
  /** 끝 2자리까지 같음. */
  SIXTH("6등", "5천 원"),
  /** 끝 1자리가 같음. */
  SEVENTH("7등", "1천 원"),
  /** 낙첨. */
  NONE("낙첨", "");

  private final String label;
  private final String prize;

  PensionRank(String label, String prize) {
    this.label = label;
    this.prize = prize;
  }

  /** 화면에 쓰는 등수 이름. 예: {@code 3등}, {@code 보너스}. */
  public String label() {
    return label;
  }

  /** 1장 당첨금(세전, 표시용). 낙첨은 빈 문자열. */
  public String prize() {
    return prize;
  }

  /** 당첨인지. */
  public boolean wins() {
    return this != NONE;
  }

  /** 1등 6자리와 오른쪽 끝부터 연속으로 같은 자리 수(0~5)에 맞는 등수. 0이면 낙첨. */
  static PensionRank bySuffix(int sameDigits) {
    return switch (sameDigits) {
      case 5 -> THIRD;
      case 4 -> FOURTH;
      case 3 -> FIFTH;
      case 2 -> SIXTH;
      case 1 -> SEVENTH;
      case 0 -> NONE;
      default -> throw new IllegalArgumentException("suffix must be 0-5");
    };
  }
}
