package com.lottery.lottery_service.pension.source;

import com.lottery.lottery_service.common.http.BoundedHttp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 동행복권 연금복권 주소(12 10절)를 시간 제한을 두고 한 번에 하나씩 부른다. 응답은 크기 상한까지만 읽고 주소 이동은 따르지 않는다. 기본 주소는 설정 {@code
 * lottery.pension-api.base-url}로 바꿀 수 있다.
 */
@Slf4j
@Component
public class DhlotteryPensionSource implements PensionSource {

  /** 결과 목록 경로. */
  static final String RESULTS = "/pt720/selectPstPt720WnList.do";

  /** 소개 경로. */
  static final String INTRO = "/pt720/selectPt720Intro.do";

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(TIMEOUT)
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();
  private final String baseUrl;

  /** 기본 주소로 만든다. */
  public DhlotteryPensionSource(
      @Value("${lottery.pension-api.base-url:https://www.dhlottery.co.kr}") String baseUrl) {
    this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
  }

  @Override
  public synchronized PensionResultListParser.Result fetchResults() {
    Optional<String> body = get(RESULTS, PensionResultListParser.MAX_BYTES);
    return body.map(PensionResultListParser::parse)
        .orElseGet(() -> PensionResultListParser.Result.failed("NETWORK"));
  }

  @Override
  public synchronized Optional<PensionIntroParser.NextRound> fetchIntro() {
    return get(INTRO, PensionIntroParser.MAX_BYTES).flatMap(PensionIntroParser::parse);
  }

  private Optional<String> get(String path, int maxBytes) {
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(baseUrl + path))
              .timeout(TIMEOUT)
              .header("Accept", "application/json")
              .GET()
              .build();
      BoundedHttp.Response response = BoundedHttp.send(http, request, maxBytes, TIMEOUT);
      if (response.status() != 200) {
        log.warn("pension source returned status={} path={}", response.status(), path);
        return Optional.empty();
      }
      return Optional.of(new String(response.body(), StandardCharsets.UTF_8));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } catch (Exception e) {
      log.warn("pension source failed path={} error={}", path, e.getClass().getSimpleName());
      return Optional.empty();
    }
  }
}
