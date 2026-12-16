package com.lottery.lottery_service.notification.personal;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PersonalWebhookTest {

  private final List<String> bodies = new CopyOnWriteArrayList<>();
  private final AtomicInteger status = new AtomicInteger(204);
  private HttpServer server;

  @AfterEach
  void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  @DisplayName("2xx면 보냄, 429면 Retry-After를 읽고, 그 밖의 상태는 상태 코드만 남긴다. 멘션은 막는다")
  void sends() throws Exception {
    PersonalWebhook webhook = new PersonalWebhook(start());

    assertThat(webhook.configured()).isTrue();
    assertThat(webhook.send("[당첨 알림] @everyone").sent()).isTrue();
    assertThat(bodies.get(0)).contains("\"allowed_mentions\":{\"parse\":[]}");

    status.set(429);
    PersonalWebhook.Result limited = webhook.send("x");
    assertThat(limited.sent()).isFalse();
    assertThat(limited.errorCode()).isEqualTo("DISCORD_429");
    assertThat(limited.retryAfter()).contains(Duration.ofMillis(2500));

    status.set(500);
    assertThat(webhook.send("x").errorCode()).isEqualTo("DISCORD_500");
  }

  @Test
  @DisplayName("주소가 없으면 설정되지 않은 것이고, 닿지 않으면 주소 없이 실패 코드만 준다")
  void unconfiguredAndUnreachable() {
    assertThat(new PersonalWebhook(" ").configured()).isFalse();
    PersonalWebhook.Result result =
        new PersonalWebhook("http://127.0.0.1:1/api/webhooks/1/secret-token").send("x");
    assertThat(result.sent()).isFalse();
    assertThat(result.errorCode()).isEqualTo("DISCORD_UNREACHABLE").doesNotContain("secret");
  }

  @Test
  @DisplayName("Retry-After는 0 이상 1시간 미만의 초만 받는다")
  void parsesRetryAfter() {
    assertThat(PersonalWebhook.retryAfter(Optional.of("3"))).contains(Duration.ofSeconds(3));
    assertThat(PersonalWebhook.retryAfter(Optional.of("abc"))).isEmpty();
    assertThat(PersonalWebhook.retryAfter(Optional.of("-1"))).isEmpty();
    assertThat(PersonalWebhook.retryAfter(Optional.of("3600"))).isEmpty();
    assertThat(PersonalWebhook.retryAfter(Optional.empty())).isEmpty();
  }

  private String start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/webhooks/1/token",
        exchange -> {
          bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          if (status.get() == 429) {
            exchange.getResponseHeaders().add("Retry-After", "2.5");
          }
          exchange.sendResponseHeaders(status.get(), -1);
          exchange.close();
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/webhooks/1/token";
  }
}
