package com.lottery.lottery_service.pension.source;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PensionIntroParserTest {

  @Test
  @DisplayName("실제 소개 표본에서 판매 회차 345와 마감(16:59:59를 17:00으로 올림)을 읽는다")
  void readsRealSample() throws IOException {
    try (InputStream in =
        PensionIntroParserTest.class.getResourceAsStream(
            "/dhlottery-pension/intro-current-round.json")) {
      String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      assertThat(PensionIntroParser.parse(body))
          .contains(new PensionIntroParser.NextRound(345, Instant.parse("2026-12-10T08:00:00Z")));
    }
  }

  @Test
  @DisplayName("정각 값은 그대로 두고, 모양이 다르거나 회차가 양수가 아니거나 시각이 틀리면 빈 값이다")
  void rejectsBadShapes() {
    assertThat(PensionIntroParser.parse(intro("346", "\"2026-12-17T17:00:00\"")))
        .contains(new PensionIntroParser.NextRound(346, Instant.parse("2026-12-17T08:00:00Z")));
    assertThat(PensionIntroParser.parse(intro("0", "\"2026-12-17T17:00:00\""))).isEmpty();
    assertThat(PensionIntroParser.parse(intro("\"346\"", "\"2026-12-17T17:00:00\""))).isEmpty();
    assertThat(PensionIntroParser.parse(intro("346", "\"2026-12-17 17:00\""))).isEmpty();
    assertThat(PensionIntroParser.parse(intro("346", "20261217"))).isEmpty();
    assertThat(PensionIntroParser.parse("<html></html>")).isEmpty();
    assertThat(PensionIntroParser.parse("{\"data\":{}}")).isEmpty();
    assertThat(PensionIntroParser.parse(null)).isEmpty();
  }

  @Test
  @DisplayName("크기 상한(64KB)을 넘는 응답은 모양이 맞아도 읽지 않는다")
  void rejectsOversizedBody() {
    String valid = intro("346", "\"2026-12-17T17:00:00\"");
    String padded =
        valid.substring(0, valid.length() - 1)
            + ",\"pad\":\""
            + "x".repeat(PensionIntroParser.MAX_BYTES)
            + "\"}";
    assertThat(PensionIntroParser.parse(padded)).isEmpty();
  }

  private static String intro(String round, String close) {
    return "{\"data\":{\"thsEpsd\":{\"ltEpsd\":" + round + ",\"epsdRflDt\":" + close + "}}}";
  }
}
