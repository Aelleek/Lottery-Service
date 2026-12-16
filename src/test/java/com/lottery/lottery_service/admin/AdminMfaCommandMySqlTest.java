package com.lottery.lottery_service.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.admin.mfa.AdminMfaStore;
import com.lottery.lottery_service.admin.mfa.Totp;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.job.JobProperties;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import com.lottery.lottery_service.support.TestSecrets;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;

/** 관리 명령으로 하는 관리자 인증 앱 등록과 첫 코드 확인을 MySQL에서 확인한다(D-069, 11 7절, T80). */
@ExtendWith(OutputCaptureExtension.class)
class AdminMfaCommandMySqlTest extends MySqlContainerSupport {

  private static final Instant T0 = Instant.parse("2026-12-05T15:00:15Z");
  private static final String GOOGLE_ID = "109876543210";
  private static final Pattern SECRET = Pattern.compile("비밀값\\(직접 입력할 때\\): ([A-Z2-7]+)");

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(T0);
  private JdbcTemplate jdbc;
  private AdminGrants grants;
  private AccountStore accounts;
  private AdminMfaStore mfa;
  private long member;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("admin_mfa_command");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM job");
    jdbc.update("DELETE FROM admin_audit_event");
    jdbc.update("DELETE FROM admin_grant");
    jdbc.update("DELETE FROM oauth_account");
    jdbc.update("DELETE FROM actor_subject");
    jdbc.update("DELETE FROM member");
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    JobStore jobs = new JobStore(jdbc, tm, clock, new JobProperties(5, Duration.ofMinutes(5)));
    mfa = new AdminMfaStore(jdbc, tm, TestSecrets.keys(), jobs, clock);
    grants =
        new AdminGrants(
            jdbc, tm, new AdminAccess(jdbc), new AdminAuditLog(jdbc, tm, clock), mfa, jobs, clock);
    accounts = new AccountStore(jdbc, tm, clock);
    member = accounts.login(OAuthProvider.GOOGLE, GOOGLE_ID).memberId();
  }

  @Test
  @DisplayName("T80: 부여 명령은 등록 정보를 출력에 한 번만 보이고, 확인 전에는 관리자 인증이 안 되며, 틀린 코드는 등록을 끝내지 않는다")
  void grantThenConfirm(CapturedOutput logs) {
    ByteArrayOutputStream printed = new ByteArrayOutputStream();
    int code =
        command(
                env()
                    .withProperty("lottery.admin.grant.role", "ADMIN")
                    .withProperty("lottery.admin.grant.reason", "첫 관리자 지정"),
                printed)
            .execute();

    String output = printed.toString(StandardCharsets.UTF_8);
    assertThat(code).isZero();
    assertThat(output).contains("otpauth://totp/").contains("--lottery.admin.mfa.confirm=");
    assertThat(output.lines().filter(l -> l.matches("\\s+\\d+\\. [A-Z2-7]{16}"))).hasSize(10);
    assertThat(output).contains("█");
    String secret = secretOf(output);
    assertThat(logs.getAll()).doesNotContain(secret).doesNotContain("otpauth://");
    assertThat(mfa.verify(member, totp(secret))).isEqualTo(AdminMfaStore.Outcome.NOT_ENROLLED);

    String wrong = totp(secret).equals("000000") ? "111111" : "000000";
    assertThat(confirm(wrong)).isEqualTo(1);
    assertThat(enrolledAt()).isZero();

    assertThat(confirm(totp(secret))).isZero();
    assertThat(enrolledAt()).isEqualTo(1);
    assertThat(audits("ADMIN_MFA_ENROLL_BY_COMMAND", "SUCCEEDED")).isEqualTo(1);
    assertThat(audits("ADMIN_MFA_CONFIRM_BY_COMMAND", "REJECTED")).isEqualTo(1);
    assertThat(audits("ADMIN_MFA_CONFIRM_BY_COMMAND", "SUCCEEDED")).isEqualTo(1);
    assertThat(auditText()).doesNotContain(secret);

    clock.set(T0.plusSeconds(30));
    assertThat(mfa.verify(member, totp(secret))).isEqualTo(AdminMfaStore.Outcome.OK);
  }

  @Test
  @DisplayName("등록을 마친 관리자에게 부여 명령을 다시 하면 새로 등록하지 않고, 초기화 명령은 새 등록 정보를 보인다")
  void regrantKeepsEnrollmentAndResetReenrolls() {
    ByteArrayOutputStream first = new ByteArrayOutputStream();
    command(env().withProperty("lottery.admin.grant.reason", "첫 관리자 지정"), first).execute();
    String secret = secretOf(first.toString(StandardCharsets.UTF_8));
    assertThat(confirm(totp(secret))).isZero();

    ByteArrayOutputStream again = new ByteArrayOutputStream();
    command(env().withProperty("lottery.admin.grant.reason", "다시 실행"), again).execute();
    assertThat(again.toString(StandardCharsets.UTF_8))
        .contains("이미 등록을 마친")
        .doesNotContain("otpauth://");
    assertThat(enrolledAt()).isEqualTo(1);

    ByteArrayOutputStream reset = new ByteArrayOutputStream();
    command(
            env()
                .withProperty("lottery.admin.grant.action", "reset-mfa")
                .withProperty("lottery.admin.grant.reason", "기기 분실"),
            reset)
        .execute();
    String next = secretOf(reset.toString(StandardCharsets.UTF_8));
    assertThat(next).isNotEqualTo(secret);
    assertThat(enrolledAt()).isZero();
  }

  @Test
  @DisplayName("확인 전에 부여 명령을 다시 하면 새 등록 정보를 보이며 이전 항목을 지우라고 알리고, 이전 비밀값 코드는 맞지 않는다")
  void regrantBeforeConfirmReplacesPendingEnrollment() {
    ByteArrayOutputStream first = new ByteArrayOutputStream();
    command(env().withProperty("lottery.admin.grant.reason", "첫 관리자 지정"), first).execute();
    String old = secretOf(first.toString(StandardCharsets.UTF_8));
    assertThat(first.toString(StandardCharsets.UTF_8)).doesNotContain("이전 항목");

    ByteArrayOutputStream again = new ByteArrayOutputStream();
    command(env().withProperty("lottery.admin.grant.reason", "출력을 잃음"), again).execute();
    String output = again.toString(StandardCharsets.UTF_8);
    String next = secretOf(output);

    assertThat(output).contains("이전 항목은 지우세요");
    assertThat(next).isNotEqualTo(old);
    assertThat(confirm(totp(old))).isEqualTo(1);
    clock.set(T0.plusSeconds(30));
    assertThat(confirm(totp(next))).isZero();
  }

  @Test
  @DisplayName("확인할 등록이 없으면 종료 코드 1이고 거부 감사가 남는다")
  void confirmWithoutEnrollment() {
    command(env().withProperty("lottery.admin.grant.reason", "첫 관리자 지정"), sink()).execute();
    mfa.reset(member);

    assertThat(confirm("123456")).isEqualTo(1);
    assertThat(audits("ADMIN_MFA_CONFIRM_BY_COMMAND", "REJECTED")).isEqualTo(1);
  }

  private int confirm(String code) {
    return command(env().withProperty("lottery.admin.mfa.confirm", code), sink()).execute();
  }

  private AdminGrantCommand command(MockEnvironment env, ByteArrayOutputStream printed) {
    return new AdminGrantCommand(
        grants, accounts, env, null, new PrintStream(printed, true, StandardCharsets.UTF_8));
  }

  private static ByteArrayOutputStream sink() {
    return new ByteArrayOutputStream();
  }

  private static MockEnvironment env() {
    return new MockEnvironment().withProperty("lottery.admin.grant.member", "google:" + GOOGLE_ID);
  }

  private static String secretOf(String output) {
    Matcher m = SECRET.matcher(output);
    assertThat(m.find()).isTrue();
    return m.group(1);
  }

  private String totp(String base32) {
    return Totp.code(decode(base32), Totp.step(clock.instant()));
  }

  private int enrolledAt() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM admin_grant WHERE member_id = ? AND mfa_enrolled_at IS NOT NULL",
        Integer.class,
        member);
  }

  private int audits(String action, String outcome) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM admin_audit_event WHERE action = ? AND outcome = ?",
        Integer.class,
        action,
        outcome);
  }

  private String auditText() {
    return String.join(
        "|",
        jdbc.queryForList(
            "SELECT CONCAT_WS('|', reason, before_json, after_json) FROM admin_audit_event",
            String.class));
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
