package com.lottery.lottery_service.result.source;

import com.lottery.lottery_service.common.number.LottoNumber;
import com.lottery.lottery_service.common.number.LottoNumbers;
import com.lottery.lottery_service.result.domain.WinningNumbers;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 동행복권 결과 응답({@code lt645/selectPstLt645InfoNew.do})을 검증해 읽는다(03 3절, 05 6절 2번). 응답의 {@code
 * data.list}는 요청 회차 주변 최대 10회차라 {@code ltEpsd}가 요청 회차인 항목을 고른다. 빈 목록이거나 모든 항목이 요청 회차보다 앞이면 미발표다.
 * HTTP 200이어도 로그인 화면 HTML, 다른 형식, 범위 밖 번호, 중복, 보너스 겹침이면 실패로 본다.
 */
public final class DrawResponseParser {

  /** 받아들이는 응답 크기 상한. 정상 응답(10회차)은 6~7KB다. */
  public static final int MAX_BYTES = 32 * 1024;

  private static final ObjectMapper MAPPER =
      JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

  private static final DateTimeFormatter DRAW_DATE =
      DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT);

  private DrawResponseParser() {}

  /** 요청한 회차의 응답을 읽는다. */
  public static ParsedDraw parse(int requestedRound, String body) {
    JsonNode list;
    try {
      list = list(body);
    } catch (InvalidBody e) {
      return new ParsedDraw.Invalid(e.reason);
    }
    JsonNode item = null;
    boolean newerSeen = false;
    boolean malformed = false;
    for (JsonNode candidate : list) {
      JsonNode round = candidate.path("ltEpsd");
      if (!round.isInt()) {
        malformed = true;
      } else if (round.asInt() == requestedRound) {
        if (item != null) {
          return new ParsedDraw.Invalid("ROUND");
        }
        item = candidate;
      } else if (round.asInt() > requestedRound) {
        newerSeen = true;
      }
    }
    if (item == null && malformed) {
      return new ParsedDraw.Invalid("ROUND");
    }
    if (item == null) {
      return newerSeen ? new ParsedDraw.Invalid("ROUND") : new ParsedDraw.NotAnnounced();
    }
    return parseItem(requestedRound, item);
  }

  /**
   * 응답에 든 회차를 모두 읽는다(과거 회차 채우기용). 항목마다 {@link #parse}와 같은 검증을 하고, 같은 회차가 두 번 나오면 그 회차는 실패로 본다.
   *
   * @return 회차 순으로 정렬한 목록. 응답 전체를 믿을 수 없으면 사유와 빈 목록
   */
  public static Listing parseAll(String body) {
    JsonNode list;
    try {
      list = list(body);
    } catch (InvalidBody e) {
      return new Listing(List.of(), e.reason);
    }
    Map<Integer, ListedDraw> byRound = new HashMap<>();
    for (JsonNode item : list) {
      JsonNode round = item.path("ltEpsd");
      if (!round.isInt() || round.asInt() <= 0) {
        continue;
      }
      int roundNo = round.asInt();
      ListedDraw listed = new ListedDraw(roundNo, drawDate(item), parseItem(roundNo, item));
      if (byRound.putIfAbsent(roundNo, listed) != null) {
        byRound.put(roundNo, new ListedDraw(roundNo, null, new ParsedDraw.Invalid("ROUND")));
      }
    }
    List<ListedDraw> draws = new ArrayList<>(byRound.values());
    draws.sort((a, b) -> Integer.compare(a.roundNo(), b.roundNo()));
    return new Listing(List.copyOf(draws), null);
  }

  private static JsonNode list(String body) {
    if (body == null || body.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
      throw new InvalidBody("SIZE");
    }
    JsonNode json;
    try {
      json = MAPPER.readTree(body);
    } catch (Exception e) {
      throw new InvalidBody("NOT_JSON");
    }
    if (json == null || !json.isObject()) {
      throw new InvalidBody("NOT_JSON");
    }
    JsonNode list = json.path("data").path("list");
    if (!list.isArray()) {
      throw new InvalidBody("SHAPE");
    }
    return list;
  }

  private static LocalDate drawDate(JsonNode item) {
    JsonNode date = item.path("ltRflYmd");
    if (!date.isString()) {
      return null;
    }
    try {
      return LocalDate.parse(date.asString(), DRAW_DATE);
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  private static ParsedDraw parseItem(int requestedRound, JsonNode item) {
    List<Integer> numbers = new ArrayList<>();
    for (int i = 1; i <= LottoNumbers.SIZE; i++) {
      JsonNode n = item.path("tm" + i + "WnNo");
      if (!n.isInt()) {
        return new ParsedDraw.Invalid("NUMBERS");
      }
      numbers.add(n.asInt());
    }
    JsonNode bonus = item.path("bnsWnNo");
    if (!bonus.isInt()) {
      return new ParsedDraw.Invalid("BONUS");
    }
    WinningNumbers winning;
    try {
      winning = new WinningNumbers(LottoNumbers.of(numbers), LottoNumber.of(bonus.asInt()));
    } catch (IllegalArgumentException e) {
      return new ParsedDraw.Invalid("NUMBERS");
    }
    List<RankPrize> prizes = new ArrayList<>();
    for (int rank = 1; rank <= OfficialDraw.UPPER_RANKS; rank++) {
      prizes.add(
          new RankPrize(
              rank,
              positive(item.path("rnk" + rank + "WnAmt")),
              nonNegative(item.path("rnk" + rank + "WnNope"))));
    }
    return new ParsedDraw.Valid(
        new OfficialDraw(requestedRound, winning, prizes, OfficialDraw.sha256(item.toString())));
  }

  private static Long positive(JsonNode node) {
    Long value = nonNegative(node);
    return value == null || value == 0 ? null : value;
  }

  private static Long nonNegative(JsonNode node) {
    if (!node.isIntegralNumber() || !node.canConvertToLong() || node.asLong() < 0) {
      return null;
    }
    return node.asLong();
  }

  /**
   * 응답에 든 회차 하나.
   *
   * @param roundNo 회차
   * @param drawDate 응답의 추첨일({@code ltRflYmd}). 없거나 형식이 틀리면 {@code null}
   * @param parsed 그 회차를 읽은 결과
   */
  public record ListedDraw(int roundNo, LocalDate drawDate, ParsedDraw parsed) {}

  /**
   * 응답 전체를 읽은 결과.
   *
   * @param draws 회차 순 목록
   * @param invalidReason 응답 전체를 믿을 수 없을 때의 사유. 읽었으면 {@code null}
   */
  public record Listing(List<ListedDraw> draws, String invalidReason) {}

  private static final class InvalidBody extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final String reason;

    InvalidBody(String reason) {
      super(reason, null, false, false);
      this.reason = reason;
    }
  }
}
