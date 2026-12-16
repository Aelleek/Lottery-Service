package com.lottery.lottery_service.account.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lottery.lottery_service.LotteryApplication;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.config.ReleaseMode;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.mock.env.MockEnvironment;

class LoginAllowlistTest {

  @Test
  @DisplayName("personal은 목록의 (제공자, 제공자 사용자 ID)만 허용하고, public은 모두 허용한다")
  void allows() {
    LoginAllowlist personal =
        new LoginAllowlist(
            ReleaseMode.PERSONAL,
            new MockEnvironment()
                .withProperty("lottery.access.allowed[0].provider", "Google")
                .withProperty("lottery.access.allowed[0].provider-user-id", " 123 ")
                .withProperty("lottery.access.allowed[0].display-name", "주인"));

    assertThat(personal.allows(OAuthProvider.GOOGLE, "123")).isTrue();
    assertThat(personal.allows(OAuthProvider.GOOGLE, "1234")).isFalse();
    assertThat(personal.allows(OAuthProvider.KAKAO, "123")).isFalse();
    assertThat(personal.displayName(OAuthProvider.GOOGLE, "123")).contains("주인");
    assertThat(new LoginAllowlist(ReleaseMode.PUBLIC, List.of()).allows(OAuthProvider.KAKAO, "1"))
        .isTrue();
  }

  @Test
  @DisplayName("personal인데 목록이 비었거나 항목이 잘못되면 만들 수 없다")
  void rejectsEmptyOrBrokenList() {
    assertThatThrownBy(() -> new LoginAllowlist(ReleaseMode.PERSONAL, new MockEnvironment()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () ->
                new LoginAllowlist(
                    ReleaseMode.PERSONAL,
                    new MockEnvironment()
                        .withProperty("lottery.access.allowed[0].provider", "google")
                        .withProperty("lottery.access.allowed[0].provider-user-id", " ")))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () ->
                new LoginAllowlist(
                    ReleaseMode.PERSONAL,
                    new MockEnvironment()
                        .withProperty("lottery.access.allowed[0].provider", "github")
                        .withProperty("lottery.access.allowed[0].provider-user-id", "1")
                        .withProperty("lottery.access.allowed[0].display-name", "x")))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  @DisplayName("같은 계정이 두 번 있으면 만들 수 없고, 제공자 사용자 ID는 255자·표시 이름은 40자까지 받는다")
  void rejectsDuplicatesAndLongValues() {
    LoginAllowlist.Entry owner = new LoginAllowlist.Entry(OAuthProvider.GOOGLE, "1", "주인");
    assertThatThrownBy(
            () ->
                new LoginAllowlist(
                    ReleaseMode.PERSONAL,
                    List.of(owner, new LoginAllowlist.Entry(OAuthProvider.GOOGLE, "1", "다른 이름"))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("duplicate");

    assertThat(new LoginAllowlist.Entry(OAuthProvider.GOOGLE, "9".repeat(255), "가".repeat(40)))
        .isNotNull();
    assertThatThrownBy(() -> new LoginAllowlist.Entry(OAuthProvider.GOOGLE, "9".repeat(256), "주인"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new LoginAllowlist.Entry(OAuthProvider.GOOGLE, "1", "가".repeat(41)))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  @DisplayName("T77: 목록이 빈 채로 personal로 띄우면 앱이 시작하지 않는다. 모르는 모드도 시작하지 않는다")
  void personalWithoutListDoesNotStart() {
    assertThatThrownBy(() -> start("--lottery.release-mode=personal"))
        .rootCause()
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("lottery.access.allowed");
    assertThatThrownBy(() -> start("--lottery.release-mode=private"))
        .rootCause()
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("lottery.release-mode");
  }

  private static void start(String arg) {
    new SpringApplicationBuilder(LotteryApplication.class)
        .properties("spring.main.web-application-type=none")
        .run(arg)
        .close();
  }
}
