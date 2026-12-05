package com.lottery.lottery_service.pension.source;

import com.lottery.lottery_service.pension.domain.InvalidPensionNumberException;
import com.lottery.lottery_service.pension.domain.PensionWinning;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 연금복권 결과 목록 응답({@code pt720/selectPstPt720WnList.do})을 검증해 읽는다(12 6.1·10절). 한 번 읽으면 발표된 모든 회차가 온다.
 * 회차마다 검증한다: 회차는 양의 정수, 추첨일은 {@code yyyyMMdd}, 조는 1~5, 두 6자리는 숫자 6글자이고 서로 다르다. 어긋난 회차는 게시하지 않고 수집
 * 실패로 센다. 같은 회차가 두 번 오면 그 회차도 실패다. 응답 전체의 모양이 다르면 모두 실패다.
 */
public final class PensionResultListParser {

  /** 받아들이는 응답 크기 상한. 344회차 목록이 약 32KB다. */
  public static final int MAX_BYTES = 512 * 1024;

  private static final ObjectMapper MAPPER =
      JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
  private static final DateTimeFormatter DATE =
      DateTimeFormatter.ofPattern("uuuuMMdd", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);

  private PensionResultListParser() {}

  /** 응답 본문을 읽는다. */
  public static Result parse(String body) {
    if (body == null || body.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
      return Result.failed("SIZE");
    }
    JsonNode json;
    try {
      json = MAPPER.readTree(body);
    } catch (RuntimeException e) {
      return Result.failed("NOT_JSON");
    }
    if (json == null || !json.isObject()) {
      return Result.failed("NOT_JSON");
    }
    JsonNode list = json.path("data").path("result");
    if (!list.isArray()) {
      return Result.failed("SHAPE");
    }
    Map<Integer, PensionDraw> draws = new HashMap<>();
    TreeSet<Integer> invalid = new TreeSet<>();
    int unreadable = 0;
    for (JsonNode item : list) {
      JsonNode roundNode = item.path("psltEpsd");
      if (!roundNode.isInt() || roundNode.asInt() <= 0) {
        unreadable++;
        continue;
      }
      int round = roundNode.asInt();
      if (invalid.contains(round)) {
        continue;
      }
      if (draws.containsKey(round)) {
        draws.remove(round);
        invalid.add(round);
        continue;
      }
      PensionDraw draw = draw(round, item);
      if (draw == null) {
        invalid.add(round);
      } else {
        draws.put(round, draw);
      }
    }
    List<PensionDraw> sorted = new ArrayList<>(draws.values());
    sorted.sort((a, b) -> Integer.compare(a.round(), b.round()));
    return new Result(List.copyOf(sorted), List.copyOf(invalid), unreadable, null);
  }

  private static PensionDraw draw(int round, JsonNode item) {
    try {
      LocalDate date = LocalDate.parse(text(item.path("psltRflYmd")), DATE);
      int group = Integer.parseInt(groupText(item.path("wnBndNo")));
      return new PensionDraw(
          round,
          date,
          PensionWinning.of(group, text(item.path("wnRnkVl")), text(item.path("bnsRnkVl"))));
    } catch (DateTimeParseException | NumberFormatException | InvalidPensionNumberException e) {
      return null;
    }
  }

  private static String text(JsonNode node) {
    if (!node.isString()) {
      throw new NumberFormatException("not a string");
    }
    return node.asString();
  }

  private static String groupText(JsonNode node) {
    if (node.isInt()) {
      return Integer.toString(node.asInt());
    }
    String value = text(node);
    if (!value.matches("[1-5]")) {
      throw new NumberFormatException("group");
    }
    return value;
  }

  /**
   * 읽은 결과.
   *
   * @param draws 검증을 통과한 회차(회차 순)
   * @param invalidRounds 검증에 실패한 회차 번호
   * @param unreadable 회차 번호부터 읽을 수 없던 항목 수
   * @param failure 응답 전체가 실패면 그 코드({@code SIZE}, {@code NOT_JSON}, {@code SHAPE}), 아니면 {@code null}
   */
  public record Result(
      List<PensionDraw> draws, List<Integer> invalidRounds, int unreadable, String failure) {

    static Result failed(String code) {
      return new Result(List.of(), List.of(), 0, code);
    }

    /** 응답 전체가 실패인지. */
    public boolean failed() {
      return failure != null;
    }
  }
}
