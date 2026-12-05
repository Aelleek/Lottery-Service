package com.lottery.lottery_service.pension.source;

import com.lottery.lottery_service.common.time.SeoulTime;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 연금복권 소개 응답({@code pt720/selectPt720Intro.do})에서 다음 회차 번호와 인터넷 판매 마감을 읽는다(12 3·10절). 마감 값은 {@code
 * 16:59:59}처럼 오므로 다음 분으로 올린다(17:00). 모양이 다르면 빈 값이다.
 */
public final class PensionIntroParser {

  /** 받아들이는 응답 크기 상한. 정상 응답은 약 2KB다. */
  public static final int MAX_BYTES = 64 * 1024;

  private static final ObjectMapper MAPPER =
      JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

  private PensionIntroParser() {}

  /** 응답 본문을 읽는다. */
  public static Optional<NextRound> parse(String body) {
    if (body == null || body.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
      return Optional.empty();
    }
    try {
      JsonNode current = MAPPER.readTree(body).path("data").path("thsEpsd");
      JsonNode round = current.path("ltEpsd");
      JsonNode close = current.path("epsdRflDt");
      if (!round.isInt() || round.asInt() <= 0 || !close.isString()) {
        return Optional.empty();
      }
      LocalDateTime local = LocalDateTime.parse(close.asString());
      LocalDateTime minute = local.truncatedTo(ChronoUnit.MINUTES);
      if (!minute.equals(local)) {
        minute = minute.plusMinutes(1);
      }
      return Optional.of(new NextRound(round.asInt(), minute.atZone(SeoulTime.ZONE).toInstant()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /**
   * 소개 응답이 알려 준 판매 회차.
   *
   * @param round 회차
   * @param salesCloseAt 인터넷 판매 마감
   */
  public record NextRound(int round, Instant salesCloseAt) {}
}
