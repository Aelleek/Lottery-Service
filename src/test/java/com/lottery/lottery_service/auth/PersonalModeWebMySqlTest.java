package com.lottery.lottery_service.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.lottery.lottery_service.account.GuestIssueService;
import com.lottery.lottery_service.common.web.SecuritySignals;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 개인 사용 릴리스({@code personal})의 꺼진 기능과 구글 로그인 허용 목록을 확인한다(11 3·4절, T76, T77). 로그인은 가짜 제공자로 끝까지 돈다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class PersonalModeWebMySqlTest extends MySqlContainerSupport {

  private static final String DB = "personal_mode";
  private static final String SESSION_COOKIE = "__Host-lottery_session";
  private static final String ALLOWED = "104400000000000000001";
  private static final String STRANGER = "107700000000000000009";
  private static final AtomicReference<String> PROVIDER_USER = new AtomicReference<>(ALLOWED);
  private static final HttpServer PROVIDER = provider();

  @Autowired private MockMvc mvc;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private SecuritySignals signals;
  @Autowired private ClientRegistrationRepository registrations;
  @Autowired private GuestIssueService guests;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) throws SQLException {
    recreateDatabase(DB);
    registry.add("spring.datasource.url", () -> databaseUrl(DB));
    registry.add("spring.datasource.username", MYSQL::getUsername);
    registry.add("spring.datasource.password", MYSQL::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
    registry.add("spring.flyway.enabled", () -> "true");
    registry.add("spring.session.jdbc.initialize-schema", () -> "never");
    registry.add("lottery.api-v1.enabled", () -> "true");
    registry.add("server.servlet.session.cookie.name", () -> SESSION_COOKIE);
    registry.add("server.servlet.session.cookie.secure", () -> "true");
    registry.add("lottery.release-mode", () -> "personal");
    registry.add("lottery.access.allowed[0].provider", () -> "google");
    registry.add("lottery.access.allowed[0].provider-user-id", () -> ALLOWED);
    registry.add("lottery.access.allowed[0].display-name", () -> "주인");
    String base = "http://127.0.0.1:" + PROVIDER.getAddress().getPort();
    String prefix = "spring.security.oauth2.client.";
    registry.add(prefix + "registration.google.client-id", () -> "fake-client");
    registry.add(prefix + "registration.google.client-secret", () -> "fake-secret");
    registry.add(
        prefix + "registration.google.authorization-grant-type", () -> "authorization_code");
    registry.add(
        prefix + "registration.google.redirect-uri",
        () -> "{baseUrl}/login/oauth2/code/{registrationId}");
    registry.add(prefix + "registration.google.scope", () -> "profile");
    registry.add(prefix + "provider.google.authorization-uri", () -> base + "/authorize");
    registry.add(prefix + "provider.google.token-uri", () -> base + "/token");
    registry.add(prefix + "provider.google.user-info-uri", () -> base + "/userinfo");
    registry.add(prefix + "provider.google.user-name-attribute", () -> "sub");
  }

  @AfterAll
  static void stopProvider() {
    PROVIDER.stop(0);
  }

  @Test
  @DisplayName("T77: 허용 목록 밖 구글 계정은 회원 행 없이 거절 화면에 그 계정 ID를 보이고, 로그에는 ID가 없다. 목록의 계정은 로그인한다")
  void allowlist(CapturedOutput logs) throws Exception {
    signals.drain();
    PROVIDER_USER.set(STRANGER);
    MvcResult start = mvc.perform(get("/oauth2/authorization/google")).andReturn();
    MvcResult denied = callback(start);

    assertThat(denied.getResponse().getStatus()).isEqualTo(403);
    assertThat(denied.getResponse().getContentAsString(StandardCharsets.UTF_8))
        .contains("허용되지 않은 계정입니다")
        .contains("google:" + STRANGER);
    assertThat(denied.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(accounts(STRANGER)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member", Long.class)).isZero();
    mvc.perform(get("/api/v1/session").cookie(sessionCookie(start)))
        .andExpect(jsonPath("$.kind").value("NONE"));
    assertThat(logs.getAll()).doesNotContain(STRANGER).contains("not on allowlist");
    assertThat(signals.drain().get(SecuritySignals.Kind.LOGIN_NOT_ALLOWED).count()).isEqualTo(1);

    PROVIDER_USER.set(ALLOWED);
    MvcResult allowedStart = mvc.perform(get("/oauth2/authorization/google")).andReturn();
    MvcResult allowed = callback(allowedStart);
    assertThat(allowed.getResponse().getStatus()).isEqualTo(302);
    assertThat(allowed.getResponse().getHeader("Location")).doesNotContain("failed");
    assertThat(accounts(ALLOWED)).isEqualTo(1);
    mvc.perform(get("/api/v1/session").cookie(sessionCookie(allowed)))
        .andExpect(jsonPath("$.kind").value("MEMBER"));
  }

  @Test
  @DisplayName(
      "T76: 비회원 자격 발급, 카카오·네이버 로그인 시작과 콜백, 수신 번호 인증, 알림 설정, 비회원 API, 귀속 가져오기, 수동 다시 보내기는 404다")
  void disabledFeaturesAreNotFound() throws Exception {
    long guestsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM actor_subject", Long.class);
    for (MvcResult result :
        new MvcResult[] {
          mvc.perform(post("/api/v1/guest-credentials")).andReturn(),
          mvc.perform(get("/oauth2/authorization/kakao")).andReturn(),
          mvc.perform(get("/oauth2/authorization/naver")).andReturn(),
          mvc.perform(get("/login/oauth2/code/kakao").param("code", "c").param("state", "s"))
              .andReturn(),
          mvc.perform(post("/api/v1/me/notification-verifications")).andReturn(),
          mvc.perform(get("/api/v1/me/notification-preference")).andReturn(),
          mvc.perform(get("/api/v1/guest/lotto/records")).andReturn(),
          mvc.perform(get("/api/v1/me/guest-claims")).andReturn(),
          mvc.perform(post("/api/v1/admin/rounds/1200/notification-dispatches")).andReturn(),
          mvc.perform(post(URI.create("/api/v1/%67uest-credentials"))).andReturn()
        }) {
      assertThat(result.getResponse().getStatus()).isEqualTo(404);
      assertThat(result.getResponse().getContentAsString()).contains("NOT_FOUND");
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM actor_subject", Long.class))
        .isEqualTo(guestsBefore);
    mvc.perform(get("/api/v1/session")).andExpect(jsonPath("$.kind").value("NONE"));
  }

  @Test
  @DisplayName("personal에서는 설정에 키가 있어도 카카오·네이버를 등록하지 않고 구글만 등록한다")
  void registersGoogleOnly() {
    assertThat(registrations.findByRegistrationId("google")).isNotNull();
    assertThat(registrations.findByRegistrationId("kakao")).isNull();
    assertThat(registrations.findByRegistrationId("naver")).isNull();
  }

  @Test
  @DisplayName("personal에서는 유효한 비회원 자격 쿠키를 가져와도 비회원으로 보지 않는다")
  void ignoresGuestCookie() throws Exception {
    GuestIssueService.Outcome issued = guests.issue(null, false, "203.0.113.7");
    String token = ((GuestIssueService.Outcome.Issued) issued).credential().token();

    mvc.perform(get("/api/v1/session").cookie(new Cookie(guests.cookieName(), token)))
        .andExpect(jsonPath("$.kind").value("NONE"));
  }

  @Test
  @DisplayName(
      "personal 재인증: 목록의 계정이면 재인증 시각을 남기고, 목록 밖 계정이 돌아오면 거절 화면을 보이며 세션은 원래 회원 그대로 재인증 시각이 없다")
  void reauthenticationWithAllowlist() throws Exception {
    PROVIDER_USER.set(ALLOWED);
    Cookie session =
        sessionCookie(callback(mvc.perform(get("/oauth2/authorization/google")).andReturn()));
    mvc.perform(get("/api/v1/session").cookie(session))
        .andExpect(jsonPath("$.kind").value("MEMBER"));

    PROVIDER_USER.set(STRANGER);
    MvcResult denied = reauth(session);
    assertThat(denied.getResponse().getStatus()).isEqualTo(403);
    assertThat(denied.getResponse().getContentAsString(StandardCharsets.UTF_8))
        .contains("허용되지 않은 계정입니다");
    assertThat(accounts(STRANGER)).isZero();
    assertThat(reauthenticated(session)).isFalse();
    mvc.perform(get("/api/v1/session").cookie(session))
        .andExpect(jsonPath("$.kind").value("MEMBER"));

    PROVIDER_USER.set(ALLOWED);
    MvcResult same = reauth(session);
    assertThat(same.getResponse().getStatus()).isEqualTo(302);
    assertThat(same.getResponse().getHeader("Location")).doesNotContain("failed");
    assertThat(reauthenticated(sessionCookie(same))).isTrue();

    jdbc.update("DELETE FROM SPRING_SESSION");
    jdbc.update("DELETE FROM oauth_account");
    jdbc.update("DELETE FROM actor_subject WHERE kind = 'MEMBER'");
    jdbc.update("DELETE FROM member");
  }

  private MvcResult reauth(Cookie session) throws Exception {
    MvcResult start =
        mvc.perform(get("/oauth2/authorization/google").param("reauth", "true").cookie(session))
            .andReturn();
    String location = start.getResponse().getHeader("Location");
    assertThat(query(location, "prompt")).isEqualTo("login");
    return mvc.perform(
            get("/login/oauth2/code/google")
                .param("code", "fake-code")
                .param("state", query(location, "state"))
                .cookie(session))
        .andReturn();
  }

  private boolean reauthenticated(Cookie cookie) {
    String id =
        new String(java.util.Base64.getDecoder().decode(cookie.getValue()), StandardCharsets.UTF_8);
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES a JOIN SPRING_SESSION s"
                + " ON s.PRIMARY_ID = a.SESSION_PRIMARY_ID WHERE s.SESSION_ID = ?"
                + " AND a.ATTRIBUTE_NAME = ?",
            Long.class,
            id,
            Reauthentication.COMPLETED_AT)
        > 0;
  }

  private MvcResult callback(MvcResult start) throws Exception {
    return mvc.perform(
            get("/login/oauth2/code/google")
                .param("code", "fake-code")
                .param("state", query(start.getResponse().getHeader("Location"), "state"))
                .cookie(sessionCookie(start)))
        .andReturn();
  }

  private long accounts(String providerUserId) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM oauth_account WHERE provider = 'GOOGLE' AND provider_user_id = ?",
        Long.class,
        providerUserId);
  }

  private static HttpServer provider() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/token",
          exchange ->
              json(
                  exchange,
                  "{\"access_token\":\"fake-at\",\"token_type\":\"bearer\",\"expires_in\":3600}"));
      server.createContext(
          "/userinfo", exchange -> json(exchange, "{\"sub\":\"" + PROVIDER_USER.get() + "\"}"));
      server.start();
      return server;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void json(HttpExchange exchange, String body) throws IOException {
    byte[] out = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, out.length);
    exchange.getResponseBody().write(out);
    exchange.close();
  }

  private static String query(String url, String name) {
    for (String pair : url.substring(url.indexOf('?') + 1).split("&")) {
      if (pair.startsWith(name + "=")) {
        return URLDecoder.decode(pair.substring(name.length() + 1), StandardCharsets.UTF_8);
      }
    }
    throw new IllegalStateException("missing query parameter");
  }

  private static Cookie sessionCookie(MvcResult result) {
    String setCookie =
        result.getResponse().getHeaders("Set-Cookie").stream()
            .filter(c -> c.startsWith(SESSION_COOKIE + "="))
            .reduce((first, second) -> second)
            .orElseThrow();
    return new Cookie(
        SESSION_COOKIE, setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';')));
  }
}
