package com.lottery.lottery_service.pension.source;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.pension.domain.PensionWinning;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PensionResultListParserTest {

  @Test
  @DisplayName("실제 목록 표본(2026-12-04, 344회차)을 모두 읽는다. 앞자리 0과 문자열 조를 그대로 둔다")
  void readsRealSample() throws IOException {
    PensionResultListParser.Result result = PensionResultListParser.parse(sample());

    assertThat(result.failed()).isFalse();
    assertThat(result.invalidRounds()).isEmpty();
    assertThat(result.draws()).hasSize(344);
    assertThat(result.draws().get(0))
        .isEqualTo(
            new PensionDraw(1, LocalDate.of(2020, 5, 7), PensionWinning.of(4, "162132", "278239")));
    assertThat(result.draws().get(343))
        .isEqualTo(
            new PensionDraw(
                344, LocalDate.of(2026, 12, 3), PensionWinning.of(2, "980317", "023986")));
    for (int i = 1; i < 344; i++) {
      assertThat(result.draws().get(i).drawDate())
          .isEqualTo(result.draws().get(i - 1).drawDate().plusDays(7));
    }
  }

  @Test
  @DisplayName("T68: 조가 6, 두 6자리가 같음, 6자리가 5글자, 날짜가 틀린 회차는 게시하지 않고 실패로 센다. 나머지 회차는 읽는다")
  void rejectsBadRounds() {
    String body =
        list(
            item(10, "20200709", "\"6\"", "\"123456\"", "\"654321\""),
            item(11, "20200716", "\"1\"", "\"123456\"", "\"123456\""),
            item(12, "20200723", "\"1\"", "\"12345\"", "\"654321\""),
            item(13, "20200230", "\"1\"", "\"123456\"", "\"654321\""),
            item(14, "20200806", "\"1\"", "123456", "\"654321\""),
            item(15, "20200813", "3", "\"000001\"", "\"999999\""),
            "{\"psltEpsd\":\"16\"}",
            item(17, "20200827", "\"2\"", "\"111111\"", "\"222222\""),
            item(17, "20200827", "\"2\"", "\"111111\"", "\"222223\""),
            item(17, "20200827", "\"2\"", "\"111111\"", "\"222224\""));

    PensionResultListParser.Result result = PensionResultListParser.parse(body);

    assertThat(result.draws())
        .containsExactly(
            new PensionDraw(
                15, LocalDate.of(2020, 8, 13), PensionWinning.of(3, "000001", "999999")));
    assertThat(result.invalidRounds()).containsExactly(10, 11, 12, 13, 14, 17);
    assertThat(result.unreadable()).isEqualTo(1);
  }

  @Test
  @DisplayName("JSON이 아니거나 모양이 다르거나 너무 크면 응답 전체가 실패다. 빈 목록은 실패가 아니다")
  void rejectsBadResponses() {
    assertThat(PensionResultListParser.parse("<html>login</html>").failure()).isEqualTo("NOT_JSON");
    assertThat(PensionResultListParser.parse("{\"data\":{}}").failure()).isEqualTo("SHAPE");
    assertThat(PensionResultListParser.parse("{\"data\":{\"result\":[]}} {}").failure())
        .isEqualTo("NOT_JSON");
    assertThat(PensionResultListParser.parse(null).failure()).isEqualTo("SIZE");
    assertThat(
            PensionResultListParser.parse(
                    "{\"data\":{\"result\":[]},\"pad\":\""
                        + "x".repeat(PensionResultListParser.MAX_BYTES)
                        + "\"}")
                .failure())
        .isEqualTo("SIZE");
    PensionResultListParser.Result empty = PensionResultListParser.parse(list());
    assertThat(empty.failed()).isFalse();
    assertThat(empty.draws()).isEmpty();
  }

  private static String list(String... items) {
    return "{\"data\":{\"result\":[" + String.join(",", items) + "]}}";
  }

  private static String item(int round, String date, String group, String first, String bonus) {
    return "{\"psltEpsd\":"
        + round
        + ",\"psltRflYmd\":\""
        + date
        + "\",\"wnBndNo\":"
        + group
        + ",\"wnRnkVl\":"
        + first
        + ",\"bnsRnkVl\":"
        + bonus
        + "}";
  }

  private static String sample() throws IOException {
    try (InputStream in =
        PensionResultListParserTest.class.getResourceAsStream(
            "/dhlottery-pension/round-list-all.json")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
