package com.lottery.lottery_service.pension.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.admin.mfa.AdminMfaStore;
import com.lottery.lottery_service.admin.mfa.Totp;
import com.lottery.lottery_service.auth.MemberPrincipal;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.time.SeoulTime;
import com.lottery.lottery_service.pension.domain.PensionWinning;
import com.lottery.lottery_service.pension.result.PensionResultPublisher;
import com.lottery.lottery_service.pension.source.PensionDraw;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import com.lottery.lottery_service.support.OpenApiContract;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 연금복권 관리자 API(결과 목록, 직접 등록, 격리 승인)의 권한·재인증·감사를 실제 보안 필터와 MySQL로 확인한다(12 6.2절). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(OpenApiContract.Config.class)
class PensionAdminWebMySqlTest extends MySqlContainerSupport {

  private static final String DB = "pension_admin_web";
  private static final AtomicInteger ROUNDS = new AtomicInteger(400);

  @Autowired private MockMvc mvc;
  @Autowired private AccountStore accounts;
  @Autowired private AdminMfaStore mfa;
  @Autowired private PensionResultPublisher publisher;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper json;
  @Autowired private SessionRepository<? extends Session> sessions;

  private final int round = ROUNDS.incrementAndGet();
  private MemberPrincipal admin;
  private Cookie session;
  private String csrf;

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
    registry.add("server.servlet.session.cookie.name", () -> "__Host-lottery_session");
  }

  @BeforeEach
  void openAdminSession() throws Exception {
    jdbc.update(
        "INSERT INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at)"
            + " VALUES (?, NOW(6) - INTERVAL 7 DAY, NOW(6) - INTERVAL 2 HOUR, NOW(6) - INTERVAL 1 HOUR)",
        round);
    admin =
        MemberPrincipal.of(
            accounts.login(OAuthProvider.GOOGLE, "admin-" + System.nanoTime()),
            OAuthProvider.GOOGLE);
    jdbc.update(
        "INSERT INTO admin_grant (member_id, role, granted_at) VALUES (?, 'ADMIN', NOW(6))",
        admin.memberId());
    byte[] secret = decode(mfa.enroll(admin.memberId()).secret());
    long step = Totp.step(Instant.now());
    mfa.confirm(admin.memberId(), Totp.code(secret, step - 1));
    MvcResult state =
        mvc.perform(get("/api/v1/session").with(oauth2Login().oauth2User(admin))).andReturn();
    session = cookie(state.getResponse().getHeader("Set-Cookie"));
    csrf = body(state).get("csrfToken").asString();
    MvcResult started =
        mvc.perform(
                as(post("/api/v1/admin/session"))
                    .contentType("application/json")
                    .content("{\"code\":\"" + Totp.code(secret, step) + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    session = cookie(started.getResponse().getHeader("Set-Cookie"));
    csrf = body(started).get("csrfToken").asString();
  }

  @Test
  @DisplayName("직접 등록은 재인증 없이 403, 재인증 뒤 201과 출처 MANUAL이다. 목록에 게시본과 게시 버전 1이 보이고 감사가 남는다")
  void registersManually() throws Exception {
    String key = UUID.randomUUID().toString();
    String body =
        "{\"first\":{\"group\":2,\"digits\":\"048217\"},\"bonusDigits\":\"700001\","
            + "\"expectedPublicationVersion\":\"0\",\"reason\":\"공식 발표 확인\"}";

    mvc.perform(manual(key, body))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("REAUTH_REQUIRED"));
    reauthenticate();
    mvc.perform(manual(key, body))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.state").value("PUBLISHED"))
        .andExpect(jsonPath("$.source").value("MANUAL"))
        .andExpect(jsonPath("$.first.digits").value("048217"));
    mvc.perform(as(get("/api/v1/admin/pension/rounds/" + round + "/results")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.publicationVersion").value("1"))
        .andExpect(jsonPath("$.results[0].state").value("VERIFIED"))
        .andExpect(jsonPath("$.results[0].source").value("MANUAL"));
    assertThat(audits("PENSION_RESULT_MANUAL_REGISTER", "SUCCEEDED")).isEqualTo(1);
    assertThat(audits("PENSION_RESULT_MANUAL_REGISTER", "REJECTED")).isEqualTo(1);

    mvc.perform(manual(key, body))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.source").value("MANUAL"));
    assertThat(audits("PENSION_RESULT_MANUAL_REGISTER", "SUCCEEDED")).isEqualTo(1);
    mvc.perform(
            manual(
                UUID.randomUUID().toString(),
                body.replace(
                    "\"expectedPublicationVersion\":\"0\"",
                    "\"expectedPublicationVersion\":\"1\"")))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("RESULT_ALREADY_PUBLISHED"));
    mvc.perform(
            manual(
                UUID.randomUUID().toString(),
                "{\"first\":{\"group\":2,\"digits\":\"048217\"},\"bonusDigits\":\"700001\","
                    + "\"expectedPublicationVersion\":\"1\",\"reason\":\" \"}"))
        .andExpect(status().isBadRequest());
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM pension_result WHERE round_no = ?", Long.class, round))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("OPERATOR는 목록만 보고 승인·직접 등록은 403, 관리자가 아닌 회원은 목록도 403이다")
  void roleBoundaries() throws Exception {
    LocalDate drawDate =
        SeoulTime.dateOf(
            jdbc.queryForObject(
                    "SELECT draw_at FROM pension_round WHERE round_no = ?",
                    LocalDateTime.class,
                    round)
                .toInstant(java.time.ZoneOffset.UTC));
    publisher.receive(new PensionDraw(round, drawDate, PensionWinning.of(1, "111111", "222222")));
    publisher.receive(new PensionDraw(round, drawDate, PensionWinning.of(1, "111112", "222222")));
    jdbc.update("UPDATE admin_grant SET role = 'OPERATOR' WHERE member_id = ?", admin.memberId());
    String resultId =
        body(mvc.perform(as(get("/api/v1/admin/pension/rounds/" + round + "/results")))
                .andExpect(status().isOk())
                .andReturn())
            .get("results")
            .get(1)
            .get("resultId")
            .asString();
    mvc.perform(approve(resultId, "1", UUID.randomUUID().toString()))
        .andExpect(status().isForbidden());
    mvc.perform(
            manual(
                UUID.randomUUID().toString(),
                "{\"first\":{\"group\":2,\"digits\":\"048217\"},\"bonusDigits\":\"700001\","
                    + "\"expectedPublicationVersion\":\"0\",\"reason\":\"확인\"}"))
        .andExpect(status().isForbidden());
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM pension_result WHERE round_no = ? AND state = 'QUARANTINED'",
                Long.class,
                round))
        .isEqualTo(1);

    MemberPrincipal member =
        MemberPrincipal.of(
            accounts.login(OAuthProvider.GOOGLE, "member-" + System.nanoTime()),
            OAuthProvider.GOOGLE);
    mvc.perform(
            get("/api/v1/admin/pension/rounds/" + round + "/results")
                .with(oauth2Login().oauth2User(member)))
        .andExpect(status().isForbidden());
  }

  @Test
  @DisplayName("격리 승인은 오래된 게시 버전이면 409이고, 맞는 버전이면 새 게시본으로 바꾸고 감사를 남긴다")
  void approvesQuarantined() throws Exception {
    LocalDate drawDate =
        SeoulTime.dateOf(
            jdbc.queryForObject(
                    "SELECT draw_at FROM pension_round WHERE round_no = ?",
                    LocalDateTime.class,
                    round)
                .toInstant(java.time.ZoneOffset.UTC));
    publisher.receive(new PensionDraw(round, drawDate, PensionWinning.of(1, "111111", "222222")));
    publisher.receive(new PensionDraw(round, drawDate, PensionWinning.of(1, "111112", "222222")));
    String resultId =
        body(mvc.perform(as(get("/api/v1/admin/pension/rounds/" + round + "/results")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[1].state").value("QUARANTINED"))
                .andReturn())
            .get("results")
            .get(1)
            .get("resultId")
            .asString();

    mvc.perform(approve(resultId, "0"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
    String key = UUID.randomUUID().toString();
    mvc.perform(approve(resultId, "1", key))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.first.digits").value("111112"))
        .andExpect(jsonPath("$.publishedRevision").value(2));
    assertThat(audits("PENSION_RESULT_PUBLISH", "SUCCEEDED")).isEqualTo(1);
    mvc.perform(approve(resultId, "1", key))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.publishedRevision").value(2));
    assertThat(audits("PENSION_RESULT_PUBLISH", "SUCCEEDED")).isEqualTo(1);
  }

  private MockHttpServletRequestBuilder manual(String key, String body) {
    return as(post("/api/v1/admin/pension/rounds/" + round + "/results"))
        .header("Idempotency-Key", key)
        .contentType("application/json")
        .content(body);
  }

  private MockHttpServletRequestBuilder approve(String resultId, String version) {
    return approve(resultId, version, UUID.randomUUID().toString());
  }

  private MockHttpServletRequestBuilder approve(String resultId, String version, String key) {
    return as(post("/api/v1/admin/pension/results/" + resultId + "/publication"))
        .header("Idempotency-Key", key)
        .contentType("application/json")
        .content("{\"expectedPublicationVersion\":\"" + version + "\",\"reason\":\"정정 확인\"}");
  }

  private long audits(String action, String outcome) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM admin_audit_event WHERE action = ? AND outcome = ?"
            + " AND actor_member_id = ?",
        Long.class,
        action,
        outcome,
        admin.memberId());
  }

  private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request) {
    MockHttpServletRequestBuilder r = request.with(oauth2Login().oauth2User(admin));
    if (session != null) {
      r = r.cookie(session);
    }
    return csrf == null ? r : r.header("X-CSRF-TOKEN", csrf);
  }

  @SuppressWarnings("unchecked")
  private void reauthenticate() {
    String id = new String(Base64.getDecoder().decode(session.getValue()), StandardCharsets.UTF_8);
    SessionRepository<Session> repository = (SessionRepository<Session>) sessions;
    Session stored = repository.findById(id);
    stored.setAttribute(
        "com.lottery.lottery_service.auth.Reauthentication.completedAt", Instant.now());
    repository.save(stored);
  }

  private JsonNode body(MvcResult result) throws Exception {
    return json.readTree(result.getResponse().getContentAsString());
  }

  private static Cookie cookie(String setCookie) {
    return new Cookie(
        "__Host-lottery_session",
        setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';')));
  }

  private static byte[] decode(String base32) {
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int buffer = 0;
    int bits = 0;
    for (char c : base32.toCharArray()) {
      buffer = (buffer << 5) | alphabet.indexOf(c);
      bits += 5;
      if (bits >= 8) {
        out.write((buffer >> (bits - 8)) & 0xff);
        bits -= 8;
      }
    }
    return out.toByteArray();
  }
}
