package com.lottery.lottery_service.notification.verify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.account.MemberLogin;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.command.CommandOperationStore;
import com.lottery.lottery_service.common.command.CommandTokenCodec;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.support.MutableClock;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import com.lottery.lottery_service.support.TestSecrets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 인증 코드 발급·확인과 발급 제한을 MySQL에서 확인한다. */
class VerificationStoreMySqlTest extends MySqlContainerSupport {

  private static final String PHONE = "01012345678";

  private static DataSource dataSource;

  private final MutableClock clock = new MutableClock(Instant.parse("2026-11-08T01:00:00Z"));
  private JdbcTemplate jdbc;
  private TransactionTemplate tx;
  private VerificationStore store;
  private ContactCipher cipher;
  private long member;
  private long other;

  @BeforeAll
  static void migrate() throws Exception {
    dataSource = migratedDatabase("verification");
  }

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    for (String t :
        List.of(
            "command_operation",
            "verification_rate_bucket",
            "verification_challenge",
            "member_contact",
            "consent_event",
            "oauth_account",
            "actor_subject",
            "member")) {
      jdbc.update("DELETE FROM " + t);
    }
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    tx = new TransactionTemplate(tm);
    cipher = new ContactCipher(TestSecrets.keys());
    store = new VerificationStore(jdbc, TestSecrets.keys(), cipher, clock);
    AccountStore accounts = new AccountStore(jdbc, tm, clock);
    member = memberOf(accounts.login(OAuthProvider.KAKAO, "a").subjectId());
    other = memberOf(accounts.login(OAuthProvider.KAKAO, "b").subjectId());
  }

  @Test
  @DisplayName("맞는 코드면 번호를 암호화해 인증하고 수신은 꺼 둔다. 같은 코드는 다시 쓸 수 없다")
  void verify() {
    IssuedChallenge c = issue(member);

    assertThat(c.code()).matches("\\d{6}");
    assertThat(c.toString()).doesNotContain(c.code());
    assertThat(verify(member, c, c.code())).isEqualTo(VerificationResult.VERIFIED);
    assertThat(verify(member, c, c.code())).isEqualTo(VerificationResult.EXPIRED);
    byte[] stored =
        jdbc.queryForObject(
            "SELECT address_ciphertext FROM member_contact WHERE member_id = ?",
            byte[].class,
            member);
    assertThat(cipher.decrypt(member, stored)).isEqualTo(PHONE);
    assertThat(jdbc.queryForObject("SELECT notify_enabled FROM member_contact", Boolean.class))
        .isFalse();
    assertThat(
            jdbc.queryForObject(
                "SELECT code_hmac IS NULL FROM verification_challenge", Boolean.class))
        .isTrue();
  }

  @Test
  @DisplayName("서버 기본 로캘이 아라비아 숫자를 쓰지 않는 곳이어도 코드는 ASCII 숫자 여섯 자리이고 그 코드로 인증된다")
  void codeUsesAsciiDigitsWhateverTheDefaultLocale() {
    Locale original = Locale.getDefault();
    IssuedChallenge c;
    try {
      Locale.setDefault(Locale.forLanguageTag("ar-SA"));
      c = issue(member);
    } finally {
      Locale.setDefault(original);
    }

    assertThat(c.code()).matches("[0-9]{6}");
    assertThat(verify(member, c, c.code())).isEqualTo(VerificationResult.VERIFIED);
  }

  @Test
  @DisplayName("오답 5회면 잠기고, 그 뒤 맞는 코드도 받지 않는다. 시도 수는 매번 커밋된다(T29)")
  void lockAfterFiveWrongAttempts() {
    IssuedChallenge c = issue(member);
    String wrong = c.code().equals("000000") ? "111111" : "000000";
    for (int i = 0; i < 4; i++) {
      assertThat(verify(member, c, wrong)).isEqualTo(VerificationResult.WRONG);
    }

    assertThat(verify(member, c, wrong)).isEqualTo(VerificationResult.LOCKED);
    assertThat(verify(member, c, c.code())).isEqualTo(VerificationResult.LOCKED);
    assertThat(jdbc.queryForObject("SELECT attempts FROM verification_challenge", Integer.class))
        .isEqualTo(5);
  }

  @Test
  @DisplayName("같은 코드를 동시에 두 번 확인하면 한 번만 인증되고, 동시 오답 8회도 시도 수는 5에서 멈추며 잠긴다(T29)")
  void concurrentVerificationNeitherReusesCodeNorBypassesLock() throws Exception {
    IssuedChallenge c = issue(member);
    List<VerificationResult> twice = parallel(2, () -> verify(member, c, c.code()));
    assertThat(twice)
        .containsExactlyInAnyOrder(VerificationResult.VERIFIED, VerificationResult.EXPIRED);

    clock.set(clock.instant().plusSeconds(60));
    IssuedChallenge next = tx.execute(s -> store.issue(member, "01099998888", 0));
    String wrong = next.code().equals("000000") ? "111111" : "000000";
    List<VerificationResult> wrongs =
        parallel(8, () -> tx.execute(s -> store.verify(member, next.publicId(), wrong, 0)));
    assertThat(wrongs).filteredOn(r -> r == VerificationResult.WRONG).hasSize(4);
    assertThat(wrongs).filteredOn(r -> r == VerificationResult.LOCKED).hasSize(4);
    assertThat(
            jdbc.queryForObject(
                "SELECT attempts FROM verification_challenge WHERE public_id = UUID_TO_BIN(?)",
                Integer.class,
                next.publicId().toString()))
        .isEqualTo(5);
    VerificationResult afterLock =
        tx.execute(s -> store.verify(member, next.publicId(), next.code(), 0));
    assertThat(afterLock).isEqualTo(VerificationResult.LOCKED);
  }

  private static <T> List<T> parallel(int n, Supplier<T> call) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(n);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return call.get();
                }));
      }
      start.countDown();
      List<T> results = new ArrayList<>();
      for (Future<T> f : futures) {
        results.add(f.get(30, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  @DisplayName("다시 발급하면 이전 코드는 무효, 5분이 지나면 만료, 연락처 버전이 바뀌면 거부")
  void reissueExpiryAndContactVersion() {
    IssuedChallenge first = issue(member);
    clock.set(clock.instant().plusSeconds(60));
    IssuedChallenge second = issue(member);

    assertThat(verify(member, first, first.code())).isEqualTo(VerificationResult.EXPIRED);
    assertThat(
            Boolean.TRUE.equals(
                tx.execute(
                    s ->
                        store.verify(member, second.publicId(), second.code(), 9)
                            == VerificationResult.CONTACT_CHANGED)))
        .isTrue();
    clock.set(second.expiresAt());
    assertThat(verify(member, second, second.code())).isEqualTo(VerificationResult.EXPIRED);
  }

  @Test
  @DisplayName("재발급은 60초 간격, 하루 5회. 다른 계정이라도 같은 번호면 번호 한도에 걸린다")
  void rateLimits() {
    issue(member);
    assertLimited(() -> issue(member), clock.instant().plusSeconds(60));
    for (int i = 0; i < 4; i++) {
      clock.set(clock.instant().plusSeconds(60));
      issue(member);
    }
    clock.set(clock.instant().plusSeconds(60));
    assertLimited(() -> issue(member), Instant.parse("2026-11-08T15:00:00Z"));
    assertLimited(() -> issue(other), Instant.parse("2026-11-08T15:00:00Z"));

    clock.set(Instant.parse("2026-11-08T15:00:00Z"));
    assertThat(issue(member)).isNotNull();
  }

  @Test
  @DisplayName("계정 한도: 같은 회원이 번호를 바꿔도 60초 간격과 하루 5회에 걸린다(02 6.4절 계정별 하루 5회)")
  void memberLimitAcrossPhones() {
    tx.execute(s -> store.issue(member, "01000000001", 0));
    assertLimited(
        () -> tx.execute(s -> store.issue(member, "01000000002", 0)),
        clock.instant().plusSeconds(60));
    for (int i = 2; i <= 5; i++) {
      clock.set(clock.instant().plusSeconds(60));
      String phone = "0100000000" + i;
      tx.execute(s -> store.issue(member, phone, 0));
    }
    clock.set(clock.instant().plusSeconds(60));

    assertLimited(
        () -> tx.execute(s -> store.issue(member, "01000000006", 0)),
        Instant.parse("2026-11-08T15:00:00Z"));
    IssuedChallenge otherMember = tx.execute(s -> store.issue(other, "01000000006", 0));
    assertThat(otherMember).isNotNull();
  }

  @Test
  @DisplayName("재발급 60초 간격은 서울 자정을 넘어도 이어진다")
  void resendGapCrossesMidnight() {
    clock.set(Instant.parse("2026-11-08T14:59:30Z"));
    issue(member);

    clock.set(Instant.parse("2026-11-08T15:00:10Z"));
    assertLimited(() -> issue(member), Instant.parse("2026-11-08T15:00:30Z"));
    clock.set(Instant.parse("2026-11-08T15:00:30Z"));
    assertThat(issue(member)).isNotNull();
  }

  @Test
  @DisplayName(
      "인증 전에는 동의할 수 없고, 인증 뒤 동의하면 수신이 켜지며, 철회하거나 번호를 다시 인증하면 꺼지고 철회 기록이 남는다. 꺼진 뒤 다시 인증하면 철회 기록을 더하지 않는다")
  void consent() {
    ConsentStore consents = new ConsentStore(jdbc, clock);
    assertThatThrownBy(() -> tx.executeWithoutResult(s -> consents.grant(member, "v1", 0)))
        .isInstanceOf(BusinessException.class);
    IssuedChallenge c = issue(member);
    verify(member, c, c.code());

    assertThatThrownBy(() -> tx.executeWithoutResult(s -> consents.grant(member, "v1", 5)))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getCode()).isEqualTo(ErrorCode.CONTACT_CHANGED));
    tx.executeWithoutResult(s -> consents.grant(member, "v1", 0));
    assertThat(jdbc.queryForObject("SELECT notify_enabled FROM member_contact", Boolean.class))
        .isTrue();

    tx.executeWithoutResult(s -> consents.withdraw(member, "v1"));
    assertThat(jdbc.queryForObject("SELECT notify_enabled FROM member_contact", Boolean.class))
        .isFalse();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM consent_event", Long.class)).isEqualTo(2);

    tx.executeWithoutResult(s -> consents.grant(member, "v1", 2));
    clock.set(clock.instant().plusSeconds(60));
    IssuedChallenge again = tx.execute(s -> store.issue(member, "01099998888", 3));
    tx.execute(s -> store.verify(member, again.publicId(), again.code(), 3));
    assertThat(jdbc.queryForObject("SELECT notify_enabled FROM member_contact", Boolean.class))
        .isFalse();
    assertThat(
            jdbc.queryForList(
                "SELECT granted FROM consent_event WHERE member_id = ? ORDER BY id",
                Boolean.class,
                member))
        .containsExactly(true, false, true, false);
    assertThat(
            jdbc.queryForObject(
                "SELECT policy_version FROM consent_event ORDER BY id DESC LIMIT 1", String.class))
        .isEqualTo("v1");

    IssuedChallenge third = issueAfterGap("01099998888", 4);
    tx.execute(s -> store.verify(member, third.publicId(), third.code(), 4));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM consent_event", Long.class)).isEqualTo(4);
  }

  private IssuedChallenge issueAfterGap(String phone, long contactVersion) {
    clock.set(clock.instant().plusSeconds(60));
    return tx.execute(s -> store.issue(member, phone, contactVersion));
  }

  @Test
  @DisplayName(
      "확인 명령: 틀린 코드는 시도 수를 커밋한 뒤 VALIDATION_FAILED, 같은 키 재전송은 같은 실패이고 시도 수가 늘지 않으며, 맞는 코드는 인증된 연락처 버전")
  void verifyCommand() {
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    MemberLogin login = new AccountStore(jdbc, tm, clock).login(OAuthProvider.KAKAO, "c");
    CommandTokenCodec codec = new CommandTokenCodec(TestSecrets.keys(), clock);
    VerifyCommandService commands =
        new VerifyCommandService(
            codec, new CommandOperationStore(jdbc, tm, clock), store, jdbc, tm);
    String token = codec.issue(login.subjectPublicId(), VerifyCommandService.OPERATION, null, null);
    IssuedChallenge c = issue(login.memberId());
    String wrong = c.code().equals("000000") ? "111111" : "000000";
    UUID wrongKey = UUID.randomUUID();

    for (int i = 0; i < 2; i++) {
      assertThatThrownBy(
              () ->
                  commands.verify(
                      login.memberId(),
                      login.subjectId(),
                      login.subjectPublicId(),
                      token,
                      wrongKey,
                      c.publicId(),
                      wrong))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT attempts FROM verification_challenge WHERE id = ?",
                Integer.class,
                c.challengeId()))
        .isEqualTo(1);

    long version =
        commands
            .verify(
                login.memberId(),
                login.subjectId(),
                login.subjectPublicId(),
                token,
                UUID.randomUUID(),
                c.publicId(),
                c.code())
            .contactVersion();
    assertThat(version)
        .isEqualTo(
            jdbc.queryForObject(
                "SELECT version FROM member_contact WHERE member_id = ?",
                Long.class,
                login.memberId()));
  }

  @Test
  @DisplayName("탈퇴를 접수한 회원은 코드가 맞아도 FORBIDDEN이고 번호가 저장되지 않는다(탈퇴 삭제와 겹치지 않게)")
  void withdrawingMemberCannotVerify() {
    DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
    MemberLogin login = new AccountStore(jdbc, tm, clock).login(OAuthProvider.KAKAO, "w");
    CommandTokenCodec codec = new CommandTokenCodec(TestSecrets.keys(), clock);
    VerifyCommandService commands =
        new VerifyCommandService(
            codec, new CommandOperationStore(jdbc, tm, clock), store, jdbc, tm);
    String token = codec.issue(login.subjectPublicId(), VerifyCommandService.OPERATION, null, null);
    IssuedChallenge c = issue(login.memberId());
    jdbc.update("UPDATE member SET state = 'WITHDRAWING' WHERE id = ?", login.memberId());

    assertThatThrownBy(
            () ->
                commands.verify(
                    login.memberId(),
                    login.subjectId(),
                    login.subjectPublicId(),
                    token,
                    UUID.randomUUID(),
                    c.publicId(),
                    c.code()))
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(ErrorCode.FORBIDDEN));
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM member_contact WHERE member_id = ?",
                Long.class,
                login.memberId()))
        .isZero();
  }

  @Test
  @DisplayName("다른 회원의 요청 ID나 없는 ID는 NOT_FOUND(404)이고, 원래 회원의 요청은 그대로 남는다")
  void otherMemberCannotVerify() {
    IssuedChallenge c = issue(member);

    assertThat(verify(other, c, c.code())).isEqualTo(VerificationResult.NOT_FOUND);
    assertThat(verify(member, new IssuedChallenge(0, UUID.randomUUID(), "000000", null), "000000"))
        .isEqualTo(VerificationResult.NOT_FOUND);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM member_contact WHERE member_id = ?", Long.class, other))
        .isZero();
    assertThat(verify(member, c, c.code())).isEqualTo(VerificationResult.VERIFIED);
  }

  @Test
  @DisplayName("자정 직전 발급이 커밋되기 전에 자정 직후 같은 번호로 요청하면 그 커밋을 기다려 60초 간격을 지킨다")
  void resendGapWaitsAcrossMidnight() throws Exception {
    clock.set(Instant.parse("2026-11-08T14:59:59Z"));
    java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.Future<?> first =
          pool.submit(
              () ->
                  tx.executeWithoutResult(
                      s -> {
                        store.issue(member, PHONE, 0);
                        held.countDown();
                        try {
                          release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                      }));
      held.await(5, java.util.concurrent.TimeUnit.SECONDS);
      clock.set(Instant.parse("2026-11-08T15:00:10Z"));
      java.util.concurrent.Future<IssuedChallenge> second = pool.submit(() -> issue(other));
      Thread.sleep(300);
      assertThat(second.isDone()).isFalse();
      release.countDown();
      first.get(5, java.util.concurrent.TimeUnit.SECONDS);

      assertThatThrownBy(() -> second.get(5, java.util.concurrent.TimeUnit.SECONDS))
          .hasCauseInstanceOf(BusinessException.class);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  private IssuedChallenge issue(long memberId) {
    return tx.execute(s -> store.issue(memberId, PHONE, 0));
  }

  private VerificationResult verify(long memberId, IssuedChallenge c, String code) {
    return tx.execute(s -> store.verify(memberId, c.publicId(), code, 0));
  }

  private void assertLimited(Supplier<IssuedChallenge> call, Instant retryAt) {
    assertThatThrownBy(call::get)
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(e.getDetails().retryAt()).isEqualTo(retryAt);
            });
  }

  private long memberOf(long subject) {
    return jdbc.queryForObject(
        "SELECT member_id FROM actor_subject WHERE id = ?", Long.class, subject);
  }
}
