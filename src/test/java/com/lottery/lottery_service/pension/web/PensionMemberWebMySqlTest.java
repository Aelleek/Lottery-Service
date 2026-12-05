package com.lottery.lottery_service.pension.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.auth.MemberPrincipal;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import com.lottery.lottery_service.support.OpenApiContract;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 연금복권 회원 API(추천, 구매 등록·취소)를 실제 보안 필터, 명령 토큰, MySQL로 확인한다(12 4·5·9절). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(OpenApiContract.Config.class)
class PensionMemberWebMySqlTest extends MySqlContainerSupport {

  private static final String DB = "pension_purchase_web";

  @Autowired private MockMvc mvc;
  @Autowired private AccountStore accounts;
  @Autowired private ObjectMapper json;
  @Autowired private JdbcTemplate jdbc;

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

  @Test
  @DisplayName(
      "회원이 연금복권 번호를 등록하면 항목별 결과를 주고, 같은 요청 재전송·명령 조회는 처음 결과다. 판매 전 회차는 422, 틀린 번호는 위치만 400")
  void registersPensionPurchase() throws Exception {
    jdbc.update(
        "INSERT IGNORE INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at) VALUES"
            + " (344, NOW(6) - INTERVAL 8 DAY, NOW(6) - INTERVAL 1 DAY, NOW(6) - INTERVAL 1 DAY),"
            + " (346, NOW(6) + INTERVAL 1 DAY, NOW(6) + INTERVAL 8 DAY, NOW(6) + INTERVAL 8 DAY)");
    MemberPrincipal member =
        MemberPrincipal.of(
            accounts.login(OAuthProvider.GOOGLE, "pension-buyer"), OAuthProvider.GOOGLE);
    MvcResult state =
        mvc.perform(get("/api/v1/session").with(oauth2Login().oauth2User(member))).andReturn();
    String csrf = body(state).get("csrfToken").asString();
    String setCookie = state.getResponse().getHeader("Set-Cookie");
    Cookie session =
        new Cookie(
            "__Host-lottery_session",
            setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';')));
    String command =
        body(mvc.perform(
                    post("/api/v1/command-tokens")
                        .cookie(session)
                        .with(oauth2Login().oauth2User(member))
                        .header("X-CSRF-TOKEN", csrf)
                        .contentType("application/json")
                        .content("{\"operation\":\"REGISTER_PENSION_PURCHASE\"}"))
                .andExpect(status().isOk())
                .andReturn())
            .get("token")
            .asString();
    String key = UUID.randomUUID().toString();
    String content =
        "{\"round\":344,\"entries\":[{\"clientItemId\":\"a\",\"ticket\":{\"group\":2,\"digits\":\"048217\"}},"
            + "{\"clientItemId\":\"b\",\"ticket\":{\"group\":2,\"digits\":\"048217\"}}]}";

    MvcResult first =
        mvc.perform(purchase(session, member, csrf, command, key, content))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items.length()").value(2))
            .andExpect(jsonPath("$.data.items[0].outcome").value("CREATED"))
            .andExpect(jsonPath("$.data.items[1].recordId").exists())
            .andReturn();
    String operationId = body(first).get("operationId").asString();
    assertThat(body(first).get("data").get("items").get(0).get("recordId"))
        .isEqualTo(body(first).get("data").get("items").get(1).get("recordId"));

    mvc.perform(purchase(session, member, csrf, command, key, content))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.operationId").value(operationId));
    mvc.perform(
            get("/api/v1/operations/" + operationId)
                .cookie(session)
                .with(oauth2Login().oauth2User(member)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[0].outcome").value("CREATED"));
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM pension_record WHERE digits = '048217'", Long.class))
        .isEqualTo(1);

    mvc.perform(
            purchase(
                session,
                member,
                csrf,
                command,
                UUID.randomUUID().toString(),
                "{\"round\":346,\"entries\":[{\"clientItemId\":\"a\",\"ticket\":{\"group\":1,\"digits\":\"000001\"}}]}"))
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("ROUND_NOT_OPEN"));

    MvcResult invalid =
        mvc.perform(
                purchase(
                    session,
                    member,
                    csrf,
                    command,
                    UUID.randomUUID().toString(),
                    "{\"round\":344,\"entries\":[{\"clientItemId\":\"a\",\"ticket\":{\"group\":1,\"digits\":\"000001\"}},"
                        + "{\"clientItemId\":\"b\",\"ticket\":{\"group\":6,\"digits\":\"731904\"}}]}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.details.fieldErrors[0].path").value("entries[1].ticket"))
            .andReturn();
    assertThat(invalid.getResponse().getContentAsString()).doesNotContain("731904");
  }

  @Test
  @DisplayName("T72: 직접 등록한 번호의 취소는 행을 지우고, 같은 요청 재전송은 같은 완료 증명이다. 다른 회원은 404, 낡은 버전은 409")
  void cancelsPensionPurchase() throws Exception {
    jdbc.update(
        "INSERT IGNORE INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at) VALUES"
            + " (344, NOW(6) - INTERVAL 8 DAY, NOW(6) - INTERVAL 1 DAY, NOW(6) - INTERVAL 1 DAY)");
    MemberPrincipal member =
        MemberPrincipal.of(
            accounts.login(OAuthProvider.GOOGLE, "pension-canceler"), OAuthProvider.GOOGLE);
    MemberPrincipal other =
        MemberPrincipal.of(
            accounts.login(OAuthProvider.GOOGLE, "pension-other"), OAuthProvider.GOOGLE);
    Login owner = login(member);
    Login stranger = login(other);
    String recordId =
        body(mvc.perform(
                    purchase(
                        owner.session(),
                        member,
                        owner.csrf(),
                        token(owner, member, "REGISTER_PENSION_PURCHASE"),
                        UUID.randomUUID().toString(),
                        "{\"round\":344,\"entries\":[{\"clientItemId\":\"a\","
                            + "\"ticket\":{\"group\":5,\"digits\":\"555555\"}}]}"))
                .andExpect(status().isOk())
                .andReturn())
            .get("data")
            .get("items")
            .get(0)
            .get("recordId")
            .asString();

    mvc.perform(cancel(stranger, other, recordId, "0", UUID.randomUUID().toString()))
        .andExpect(status().isNotFound());
    mvc.perform(cancel(owner, member, recordId, "7", UUID.randomUUID().toString()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
    String key = UUID.randomUUID().toString();
    String token = token(owner, member, "CANCEL_PENSION_PURCHASE");
    MvcResult done =
        mvc.perform(cancel(owner, member, recordId, "0", key, token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.outcome").value("RECORD_DELETED"))
            .andReturn();
    mvc.perform(cancel(owner, member, recordId, "0", key, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.operationId").value(body(done).get("operationId").asString()));
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM pension_record WHERE public_id = UUID_TO_BIN(?)",
                Long.class,
                recordId))
        .isZero();
  }

  @Test
  @DisplayName("T71: 세트 추천은 같은 6자리의 1~5조를 저장하고, 같은 요청 재전송·명령 조회는 같은 5장이다. 마감한 회차 추천은 409이고 저장 0")
  void recommendsPensionTickets() throws Exception {
    jdbc.update(
        "INSERT IGNORE INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at) VALUES"
            + " (344, NOW(6) - INTERVAL 8 DAY, NOW(6) - INTERVAL 1 DAY, NOW(6) - INTERVAL 1 DAY),"
            + " (345, NOW(6) - INTERVAL 1 DAY, NOW(6) + INTERVAL 6 DAY, NOW(6) + INTERVAL 6 DAY)");
    MemberPrincipal member =
        MemberPrincipal.of(
            accounts.login(OAuthProvider.GOOGLE, "pension-picker"), OAuthProvider.GOOGLE);
    Login login = login(member);
    String token = token(login, member, "RECOMMEND_PENSION");
    String key = UUID.randomUUID().toString();

    MvcResult first =
        mvc.perform(recommend(login, member, token, key, "{\"round\":345,\"mode\":\"SET\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.tickets.length()").value(5))
            .andExpect(jsonPath("$.data.tickets[0].ticket.group").value(1))
            .andExpect(jsonPath("$.data.tickets[4].ticket.group").value(5))
            .andReturn();
    JsonNode tickets = body(first).get("data").get("tickets");
    String digits = tickets.get(0).get("ticket").get("digits").asString();
    for (JsonNode t : tickets) {
      assertThat(t.get("ticket").get("digits").asString()).isEqualTo(digits);
    }
    mvc.perform(recommend(login, member, token, key, "{\"round\":345,\"mode\":\"SET\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.tickets[2].ticket.digits").value(digits));
    mvc.perform(
            get("/api/v1/operations/" + body(first).get("operationId").asString())
                .cookie(login.session())
                .with(oauth2Login().oauth2User(member)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.tickets[3].ticket.digits").value(digits));

    mvc.perform(
            recommend(
                login,
                member,
                token(login, member, "RECOMMEND_PENSION"),
                UUID.randomUUID().toString(),
                "{\"round\":344,\"mode\":\"SEPARATE\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("ROUND_CHANGED"));
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM pension_record r JOIN actor_subject s ON s.id = r.owner_subject_id"
                    + " WHERE s.member_id = ? AND r.round_no = 344",
                Long.class,
                member.memberId()))
        .isZero();
  }

  @Test
  @DisplayName(
      "따로 5장 추천을 저장하고, 내 기록 API는 회차의 기록을 no-store로 주며 다른 회원에게는 보이지 않는다. 회차 0과 너무 긴 cursor는 400, 비로그인은 401")
  void separateRecommendationAndMyRecords() throws Exception {
    jdbc.update(
        "INSERT IGNORE INTO pension_round (round_no, sales_open_at, sales_close_at, draw_at) VALUES"
            + " (345, NOW(6) - INTERVAL 1 DAY, NOW(6) + INTERVAL 6 DAY, NOW(6) + INTERVAL 6 DAY)");
    MemberPrincipal member =
        MemberPrincipal.of(
            accounts.login(OAuthProvider.GOOGLE, "pension-lister-" + System.nanoTime()),
            OAuthProvider.GOOGLE);
    Login login = login(member);
    mvc.perform(
            recommend(
                login,
                member,
                token(login, member, "RECOMMEND_PENSION"),
                UUID.randomUUID().toString(),
                "{\"round\":345,\"mode\":\"SEPARATE\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.mode").value("SEPARATE"))
        .andExpect(jsonPath("$.data.tickets.length()").value(5));

    mvc.perform(
            get("/api/v1/me/pension/records?round=345")
                .cookie(login.session())
                .with(oauth2Login().oauth2User(member)))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", containsString("no-store")))
        .andExpect(jsonPath("$.round").value(345))
        .andExpect(jsonPath("$.items.length()").value(5))
        .andExpect(jsonPath("$.items[0].recommended").value(true))
        .andExpect(jsonPath("$.items[0].purchased").value(false));

    MemberPrincipal other =
        MemberPrincipal.of(
            accounts.login(OAuthProvider.GOOGLE, "pension-other-" + System.nanoTime()),
            OAuthProvider.GOOGLE);
    mvc.perform(get("/api/v1/me/pension/records?round=345").with(oauth2Login().oauth2User(other)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));
    mvc.perform(get("/api/v1/me/pension/records?round=0").with(oauth2Login().oauth2User(member)))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/v1/me/pension/records?round=345&cursor=" + "a".repeat(4097))
                .with(oauth2Login().oauth2User(member)))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/me/pension/records?round=345")).andExpect(status().isUnauthorized());
  }

  private MockHttpServletRequestBuilder recommend(
      Login login, MemberPrincipal member, String token, String key, String content) {
    return post("/api/v1/pension/recommendations")
        .cookie(login.session())
        .with(oauth2Login().oauth2User(member))
        .header("X-CSRF-TOKEN", login.csrf())
        .header("X-Command-Token", token)
        .header("Idempotency-Key", key)
        .contentType("application/json")
        .content(content);
  }

  private record Login(Cookie session, String csrf) {}

  private Login login(MemberPrincipal member) throws Exception {
    MvcResult state =
        mvc.perform(get("/api/v1/session").with(oauth2Login().oauth2User(member))).andReturn();
    String setCookie = state.getResponse().getHeader("Set-Cookie");
    return new Login(
        new Cookie(
            "__Host-lottery_session",
            setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';'))),
        body(state).get("csrfToken").asString());
  }

  private String token(Login login, MemberPrincipal member, String operation) throws Exception {
    return body(mvc.perform(
                post("/api/v1/command-tokens")
                    .cookie(login.session())
                    .with(oauth2Login().oauth2User(member))
                    .header("X-CSRF-TOKEN", login.csrf())
                    .contentType("application/json")
                    .content("{\"operation\":\"" + operation + "\"}"))
            .andExpect(status().isOk())
            .andReturn())
        .get("token")
        .asString();
  }

  private MockHttpServletRequestBuilder cancel(
      Login login, MemberPrincipal member, String recordId, String version, String key)
      throws Exception {
    return cancel(
        login, member, recordId, version, key, token(login, member, "CANCEL_PENSION_PURCHASE"));
  }

  private MockHttpServletRequestBuilder cancel(
      Login login,
      MemberPrincipal member,
      String recordId,
      String version,
      String key,
      String token) {
    return post("/api/v1/me/pension/records/" + recordId + "/cancel-purchase")
        .cookie(login.session())
        .with(oauth2Login().oauth2User(member))
        .header("X-CSRF-TOKEN", login.csrf())
        .header("X-Command-Token", token)
        .header("Idempotency-Key", key)
        .contentType("application/json")
        .content("{\"expectedVersion\":\"" + version + "\"}");
  }

  private MockHttpServletRequestBuilder purchase(
      Cookie session,
      MemberPrincipal member,
      String csrf,
      String command,
      String key,
      String content) {
    return post("/api/v1/me/pension/purchases")
        .cookie(session)
        .with(oauth2Login().oauth2User(member))
        .header("X-CSRF-TOKEN", csrf)
        .header("X-Command-Token", command)
        .header("Idempotency-Key", key)
        .contentType("application/json")
        .content(content);
  }

  private JsonNode body(MvcResult result) throws Exception {
    return json.readTree(result.getResponse().getContentAsString());
  }
}
