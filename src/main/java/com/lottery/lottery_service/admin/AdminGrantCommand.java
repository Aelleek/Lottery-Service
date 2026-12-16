package com.lottery.lottery_service.admin;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.account.MemberLogin;
import com.lottery.lottery_service.admin.mfa.AdminMfaStore;
import com.lottery.lottery_service.admin.mfa.TerminalQr;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 서버 관리 명령으로 관리자 권한을 주거나 회수하거나 다중 요소 인증을 초기화하고 끝낸다(C-33). {@code action}은 {@code grant}(기본), {@code
 * revoke}, {@code reset-mfa}다. 부여와 초기화 뒤에는 인증 앱 등록 정보를 명령 출력에 한 번만 보이고, {@code
 * lottery.admin.mfa.confirm}으로 첫 코드를 확인해야 등록이 끝난다(D-069, 11 7절). 회원은 외부 ID나 {@code 제공자:제공자 사용자 ID}로
 * 찾는다. 예:
 *
 * <pre>
 * java -jar app.jar --lottery.admin.grant.member=google:1234567890 --lottery.admin.grant.role=ADMIN \
 *   --lottery.admin.grant.reason="첫 관리자 지정"
 * java -jar app.jar --lottery.admin.grant.member=google:1234567890 --lottery.admin.mfa.confirm=123456
 * java -jar app.jar --lottery.admin.grant.member=회원외부ID --lottery.admin.grant.action=reset-mfa \
 *   --lottery.admin.grant.reason="하나뿐인 ADMIN의 기기 분실"
 * </pre>
 *
 * 이 값이 없으면 동작하지 않는다. 웹 요청으로는 실행할 수 없다. 등록 정보는 표준 출력에만 쓰고 로그에는 남기지 않는다.
 */
@Component
@ConditionalOnProperty(prefix = "lottery.admin.grant", name = "member")
public class AdminGrantCommand implements ApplicationRunner {

  private final AdminGrants grants;
  private final AccountStore accounts;
  private final Environment env;
  private final ConfigurableApplicationContext context;
  private final PrintStream out;

  /** 명령을 만든다. */
  @Autowired
  public AdminGrantCommand(
      AdminGrants grants,
      AccountStore accounts,
      Environment env,
      ConfigurableApplicationContext context) {
    this(grants, accounts, env, context, new PrintStream(System.out, true, StandardCharsets.UTF_8));
  }

  AdminGrantCommand(
      AdminGrants grants,
      AccountStore accounts,
      Environment env,
      ConfigurableApplicationContext context,
      PrintStream out) {
    this.grants = grants;
    this.accounts = accounts;
    this.env = env;
    this.context = context;
    this.out = out;
  }

  @Override
  public void run(ApplicationArguments args) {
    int code = execute();
    System.exit(SpringApplication.exit(context, () -> code));
  }

  /**
   * 설정 값대로 부여·회수·초기화·등록 확인 중 하나를 한다. 모르는 동작이면 아무것도 바꾸지 않고 예외.
   *
   * @return 종료 코드. 등록 확인이 맞지 않으면 1, 나머지는 0
   */
  int execute() {
    UUID member = member(env.getRequiredProperty("lottery.admin.grant.member"));
    String confirm = env.getProperty("lottery.admin.mfa.confirm");
    if (confirm != null) {
      if (env.containsProperty("lottery.admin.grant.action")) {
        throw new IllegalArgumentException("mfa confirm cannot be combined with an action");
      }
      return confirm(member, confirm.trim());
    }
    String reason = env.getRequiredProperty("lottery.admin.grant.reason");
    String action = env.getProperty("lottery.admin.grant.action", "grant").toLowerCase(Locale.ROOT);
    switch (action) {
      case "grant" -> {
        grants.grantByCommand(
            member,
            AdminRole.valueOf(
                env.getProperty("lottery.admin.grant.role", "ADMIN").toUpperCase(Locale.ROOT)),
            reason);
        printEnrollment(grants.enrollByCommand(member));
      }
      case "revoke" -> grants.revokeByCommand(member, reason);
      case "reset-mfa" -> {
        grants.resetMfaByCommand(member, reason);
        printEnrollment(grants.enrollByCommand(member));
      }
      default -> throw new IllegalArgumentException("unknown admin grant action");
    }
    return 0;
  }

  private int confirm(UUID member, String code) {
    AdminMfaStore.Outcome outcome = grants.confirmByCommand(member, code);
    out.println(
        switch (outcome) {
          case OK -> "인증 앱 등록을 마쳤습니다. 이제 관리자 세션을 시작할 수 있습니다.";
          case INVALID -> "코드가 맞지 않습니다. 등록은 아직 끝나지 않았습니다. 인증 앱의 새 코드로 다시 실행하세요.";
          case LOCKED -> "틀린 코드가 많아 잠겼습니다. 15분 뒤 다시 실행하세요.";
          case NOT_ENROLLED -> "확인할 등록이 없습니다. 이미 등록을 마쳤거나, 부여·초기화 명령을 먼저 실행해야 합니다.";
        });
    return outcome == AdminMfaStore.Outcome.OK ? 0 : 1;
  }

  private void printEnrollment(Optional<AdminGrants.CommandEnrollment> enrollment) {
    if (enrollment.isEmpty()) {
      out.println("이미 등록을 마친 인증 앱이 있어 새로 등록하지 않았습니다. 바꾸려면 reset-mfa를 실행하세요.");
      return;
    }
    if (enrollment.get().replacedUnconfirmed()) {
      out.println("확인 전 등록을 새 것으로 바꿨습니다. 인증 앱에 넣은 이전 항목은 지우세요.");
    }
    AdminMfaStore.Enrollment e = enrollment.get().enrollment();
    out.println("인증 앱 등록 정보입니다. 지금 한 번만 보입니다. 화면을 저장하거나 로그로 남기지 마세요.");
    out.println();
    out.print(TerminalQr.render(e.otpauthUri()));
    out.println();
    out.println("등록 주소: " + e.otpauthUri());
    out.println("비밀값(직접 입력할 때): " + e.secret());
    out.println();
    out.println("복구 코드(각각 한 번 쓸 수 있습니다. 안전한 곳에 적어 두세요):");
    for (int i = 0; i < e.recoveryCodes().size(); i++) {
      out.println(String.format(Locale.ROOT, "  %2d. %s", i + 1, e.recoveryCodes().get(i)));
    }
    out.println();
    out.println("인증 앱에 등록한 뒤 첫 코드로 확인해야 등록이 끝납니다:");
    out.println(
        "  java -jar app.jar --lottery.admin.grant.member="
            + env.getRequiredProperty("lottery.admin.grant.member")
            + " --lottery.admin.mfa.confirm=<6자리>");
  }

  private UUID member(String value) {
    int colon = value.indexOf(':');
    if (colon < 0) {
      return UUID.fromString(value.trim());
    }
    OAuthProvider provider =
        OAuthProvider.fromRegistrationId(value.substring(0, colon).trim())
            .orElseThrow(() -> new IllegalArgumentException("unknown provider"));
    return accounts
        .find(provider, value.substring(colon + 1).trim())
        .map(MemberLogin::memberPublicId)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "회원을 찾을 수 없습니다."));
  }
}
