package com.lottery.lottery_service.notification.personal;

import com.lottery.lottery_service.common.http.BoundedHttp;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * 개인 당첨 알림을 보내는 Discord 웹훅(11 6절, D-067). 주소는 {@code config/integrations.yml}의 {@code
 * lottery.integrations.personal-discord-webhook-url}이고 운영자 알림 웹훅과 따로 둔다. 결과와 로그에는 주소(토큰 포함)를 넣지
 * 않는다.
 */
@Slf4j
@Component
public class PersonalWebhook {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final int MAX_BODY = 64 * 1024;
  private static final Duration MAX_RETRY_AFTER = Duration.ofHours(1);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
  private final String webhookUrl;

  /** 웹훅 주소로 만든다. 비어 있으면 {@link #configured()}가 거짓이다. */
  public PersonalWebhook(
      @Value("${lottery.integrations.personal-discord-webhook-url:}") String webhookUrl) {
    this.webhookUrl = webhookUrl == null ? "" : webhookUrl.strip();
  }

  /** 주소가 있는지. */
  public boolean configured() {
    return !webhookUrl.isEmpty();
  }

  /** 메시지 한 건을 보낸다. 예외를 던지지 않고 결과로 돌려준다. */
  public Result send(String content) {
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(webhookUrl))
              .timeout(TIMEOUT)
              .header("Content-Type", "application/json")
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      MAPPER.writeValueAsString(
                          Map.of(
                              "content", content, "allowed_mentions", Map.of("parse", List.of())))))
              .build();
      BoundedHttp.Response response = BoundedHttp.send(http, request, MAX_BODY, TIMEOUT);
      if (response.status() / 100 == 2) {
        return Result.ok();
      }
      if (response.status() == 429) {
        return Result.failed(
            "DISCORD_429", retryAfter(response.headers().firstValue("Retry-After")));
      }
      return Result.failed("DISCORD_" + response.status(), Optional.empty());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Result.failed("DISCORD_INTERRUPTED", Optional.empty());
    } catch (IOException | IllegalArgumentException | JacksonException e) {
      log.warn("personal webhook failed cause={}", e.getClass().getSimpleName());
      return Result.failed("DISCORD_UNREACHABLE", Optional.empty());
    }
  }

  static Optional<Duration> retryAfter(Optional<String> header) {
    try {
      return header
          .map(String::trim)
          .map(Double::parseDouble)
          .filter(seconds -> seconds >= 0 && seconds < MAX_RETRY_AFTER.toSeconds())
          .map(seconds -> Duration.ofMillis((long) Math.ceil(seconds * 1000)));
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
  }

  /**
   * 보낸 결과.
   *
   * @param sent 보냈는지
   * @param errorCode 못 보냈을 때 job에 남길 코드
   * @param retryAfter Discord가 429로 알려 준 대기 시간
   */
  public record Result(boolean sent, String errorCode, Optional<Duration> retryAfter) {

    static Result ok() {
      return new Result(true, null, Optional.empty());
    }

    static Result failed(String errorCode, Optional<Duration> retryAfter) {
      return new Result(false, errorCode, retryAfter);
    }
  }
}
