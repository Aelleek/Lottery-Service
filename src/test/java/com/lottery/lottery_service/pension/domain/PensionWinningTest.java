package com.lottery.lottery_service.pension.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PensionWinningTest {

  private static final PensionWinning EXAMPLE = PensionWinning.of(1, "123456", "654321");

  @ParameterizedTest(name = "{0}조 {1} → {2}")
  @CsvSource({
    "1, 123456, FIRST",
    "3, 123456, SECOND",
    "5, 654321, BONUS",
    "2, 023456, THIRD",
    "4, 993456, FOURTH",
    "1, 000456, FIFTH",
    "1, 000056, SIXTH",
    "1, 000006, SEVENTH",
    "1, 123450, NONE",
    "1, 000000, NONE"
  })
  @DisplayName("T66: 1등 1조 123456, 보너스 654321에서 등수는 끝자리부터 연속으로 같은 자리 수로 정한다")
  void ranksExample(int group, String digits, PensionRank expected) {
    assertThat(EXAMPLE.rank(PensionNumber.of(group, digits))).isEqualTo(expected);
  }

  @ParameterizedTest(name = "317회 {0}조 {1} → {2}")
  @CsvSource({"1, 719917, BONUS", "3, 719917, BONUS", "3, 827917, FIRST", "2, 000917, FIFTH"})
  @DisplayName(
      "T67: 보너스와 1등 끝 3자리가 같은 317회(1등 3조 827917, 보너스 719917)에서 보너스 번호는 보너스 하나만 받는다(공식 확인 결과)")
  void bonusOutranksSuffixMatch(int group, String digits, PensionRank expected) {
    PensionWinning round317 = PensionWinning.of(3, "827917", "719917");
    assertThat(round317.rank(PensionNumber.of(group, digits))).isEqualTo(expected);
  }

  @ParameterizedTest(name = "344회 {0}조 {1} → {2}")
  @CsvSource({
    "2, 980317, FIRST",
    "1, 980317, SECOND",
    "2, 080317, THIRD",
    "3, 000007, SEVENTH",
    "4, 023986, BONUS",
    "2, 980000, NONE"
  })
  @DisplayName("344회(1등 2조 980317, 보너스 023986)의 공식 확인 결과와 같다. 앞자리만 같으면 낙첨이다")
  void matchesOfficialChecker344(int group, String digits, PensionRank expected) {
    PensionWinning round344 = PensionWinning.of(2, "980317", "023986");
    assertThat(round344.rank(PensionNumber.of(group, digits))).isEqualTo(expected);
  }

  @Test
  @DisplayName("1회(1등 4조 162132, 보너스 278239): 조만 다르면 2등, 보너스는 조와 상관없다")
  void round1() {
    PensionWinning round1 = PensionWinning.of(4, "162132", "278239");
    assertThat(round1.rank(PensionNumber.of(4, "162132"))).isEqualTo(PensionRank.FIRST);
    assertThat(round1.rank(PensionNumber.of(5, "162132"))).isEqualTo(PensionRank.SECOND);
    assertThat(round1.rank(PensionNumber.of(1, "278239"))).isEqualTo(PensionRank.BONUS);
    assertThat(round1.rank(PensionNumber.of(4, "962132"))).isEqualTo(PensionRank.THIRD);
    assertThat(round1.rank(PensionNumber.of(4, "162133"))).isEqualTo(PensionRank.NONE);
  }

  @Test
  @DisplayName("한 장의 모든 6자리에 대해 등수는 하나이고, 끝자리가 다르면 1등·2등·보너스가 아닌 한 낙첨이다")
  void exhaustiveSmallSpace() {
    for (int i = 0; i < 1_000_000; i += 7) {
      String digits = String.format(java.util.Locale.ROOT, "%06d", i);
      PensionRank rank = EXAMPLE.rank(PensionNumber.of(2, digits));
      if (digits.charAt(5) != '6' && !digits.equals("654321")) {
        assertThat(rank).isEqualTo(PensionRank.NONE);
      }
    }
  }

  @Test
  @DisplayName("조는 1~5, 6자리는 숫자 6글자, 보너스는 1등과 달라야 한다. 오류 메시지에 입력 원문을 넣지 않는다")
  void validates() {
    assertThatThrownBy(() -> PensionNumber.of(0, "123456"))
        .isInstanceOf(InvalidPensionNumberException.class);
    assertThatThrownBy(() -> PensionNumber.of(6, "123456"))
        .isInstanceOf(InvalidPensionNumberException.class);
    for (String bad : new String[] {"12345", "1234567", "12345a", "１２３４５６", " 23456", null}) {
      assertThatThrownBy(() -> PensionNumber.of(1, bad))
          .isInstanceOf(InvalidPensionNumberException.class)
          .satisfies(e -> assertThat(e.getMessage()).doesNotContain("1234"));
    }
    assertThatThrownBy(() -> PensionWinning.of(1, "123456", "123456"))
        .isInstanceOf(InvalidPensionNumberException.class);
    assertThat(PensionNumber.of(3, "048217")).hasToString("3조 048217");
    assertThat(PensionRank.BONUS.label()).isEqualTo("보너스");
    assertThat(PensionRank.NONE.wins()).isFalse();
  }
}
