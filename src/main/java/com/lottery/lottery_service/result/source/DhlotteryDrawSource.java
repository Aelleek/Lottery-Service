package com.lottery.lottery_service.result.source;

import com.lottery.lottery_service.common.http.BoundedHttp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 동행복권 결과 응답({@code lt645/selectPstLt645InfoNew.do?srchDir=center&srchLtEpsd=})을 시간 제한을 두고 부른다. 응답은
 * 크기 상한보다 1바이트 더까지만 읽어 큰 본문을 메모리에 다 올리지 않는다. 주소 이동은 따르지 않는다. 주소는 설정으로 바꿀 수 있다.
 */
@Slf4j
@Component
public class DhlotteryDrawSource implements DrawSource {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  private final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(TIMEOUT)
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();
  private final String baseUrl;

  /** 주소로 만든다. */
  public DhlotteryDrawSource(
      @Value(
              "${lottery.result-api.url:https://www.dhlottery.co.kr/lt645/selectPstLt645InfoNew.do?srchDir=center&srchLtEpsd=}")
          String baseUrl) {
    this.baseUrl = baseUrl;
  }

  @Override
  public ParsedDraw fetch(int roundNo) {
    Body body = get(roundNo);
    return body.invalidReason() != null
        ? new ParsedDraw.Invalid(body.invalidReason())
        : DrawResponseParser.parse(roundNo, body.text());
  }

  @Override
  public DrawResponseParser.Listing fetchAround(int roundNo) {
    Body body = get(roundNo);
    return body.invalidReason() != null
        ? new DrawResponseParser.Listing(List.of(), body.invalidReason())
        : DrawResponseParser.parseAll(body.text());
  }

  private Body get(int roundNo) {
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(baseUrl + roundNo)).timeout(TIMEOUT).GET().build();
      BoundedHttp.Response response =
          BoundedHttp.send(http, request, DrawResponseParser.MAX_BYTES, TIMEOUT);
      if (response.status() != 200) {
        return new Body(null, "HTTP_" + response.status());
      }
      return new Body(new String(response.body(), StandardCharsets.UTF_8), null);
    } catch (BoundedHttp.TooLargeException e) {
      return new Body(null, "SIZE");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Body(null, "INTERRUPTED");
    } catch (Exception e) {
      log.warn("result api failed round={} error={}", roundNo, e.getClass().getSimpleName());
      return new Body(null, "NETWORK");
    }
  }

  private record Body(String text, String invalidReason) {}
}
