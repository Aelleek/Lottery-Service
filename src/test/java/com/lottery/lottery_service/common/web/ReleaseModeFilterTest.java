package com.lottery.lottery_service.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReleaseModeFilterTest {

  @Test
  @DisplayName("개인 사용 릴리스에서 꺼지는 경로만 고르고, 구글 로그인과 회원 API는 남긴다")
  void choosesDisabledPaths() {
    assertThat(ReleaseModeFilter.off("/api/v1/guest-credentials")).isTrue();
    assertThat(ReleaseModeFilter.off("/api/v1/guest/lotto/records")).isTrue();
    assertThat(ReleaseModeFilter.off("/api/v1/me/guest-claims/abc/imports")).isTrue();
    assertThat(ReleaseModeFilter.off("/api/v1/me/notification-verifications/x/verify")).isTrue();
    assertThat(ReleaseModeFilter.off("/api/v1/me/notification-preference")).isTrue();
    assertThat(ReleaseModeFilter.off("/api/v1/admin/rounds/1200/notification-dispatches")).isTrue();
    assertThat(ReleaseModeFilter.off("/oauth2/authorization/KAKAO")).isTrue();
    assertThat(ReleaseModeFilter.off("/login/oauth2/code/naver")).isTrue();

    assertThat(ReleaseModeFilter.off("/oauth2/authorization/google")).isFalse();
    assertThat(ReleaseModeFilter.off("/login/oauth2/code/google")).isFalse();
    assertThat(ReleaseModeFilter.off("/api/v1/session")).isFalse();
    assertThat(ReleaseModeFilter.off("/api/v1/me/lotto/records")).isFalse();
    assertThat(ReleaseModeFilter.off("/api/v1/guestbook")).isFalse();
    assertThat(ReleaseModeFilter.off("/api/v1/admin/rounds/1200/notification-status")).isFalse();
  }
}
