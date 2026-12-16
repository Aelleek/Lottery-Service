package com.lottery.lottery_service.pension.source;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DhlotteryPensionSourceTest {

  private final AtomicInteger status = new AtomicInteger(200);
  private HttpServer server;

  @AfterEach
  void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  @DisplayName("결과 목록과 소개를 정해진 경로로 읽고, 200이 아니거나 닿지 않으면 실패로 돌려준다")
  void fetches() throws Exception {
    DhlotteryPensionSource source = new DhlotteryPensionSource(start() + "/");

    assertThat(source.fetchResults().draws()).hasSize(344);
    assertThat(source.fetchIntro()).map(PensionIntroParser.NextRound::round).contains(345);

    status.set(503);
    assertThat(source.fetchResults().failure()).isEqualTo("NETWORK");
    assertThat(source.fetchIntro()).isEmpty();
    assertThat(new DhlotteryPensionSource("http://127.0.0.1:1").fetchResults().failed()).isTrue();
  }

  private String start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    serve(DhlotteryPensionSource.RESULTS, "/dhlottery-pension/round-list-all.json");
    serve(DhlotteryPensionSource.INTRO, "/dhlottery-pension/intro-current-round.json");
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private void serve(String path, String resource) {
    server.createContext(
        path,
        exchange -> {
          byte[] body;
          try (InputStream in = DhlotteryPensionSourceTest.class.getResourceAsStream(resource)) {
            body = in.readAllBytes();
          }
          exchange.sendResponseHeaders(status.get(), body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
  }
}
