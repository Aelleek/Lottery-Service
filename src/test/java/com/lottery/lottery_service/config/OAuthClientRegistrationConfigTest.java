package com.lottery.lottery_service.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientProperties;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;

class OAuthClientRegistrationConfigTest {

  private final OAuthClientRegistrationConfig config = new OAuthClientRegistrationConfig();

  @Test
  @DisplayName("personal은 구글만 등록한다")
  void personalRegistersOnlyGoogle() {
    ClientRegistrationRepository repo =
        config.clientRegistrationRepository(
            properties("google-id", "google-secret"), ReleaseMode.PERSONAL);

    assertThat(repo.findByRegistrationId("google")).isNotNull();
    assertThat(repo.findByRegistrationId("kakao")).isNull();
  }

  @Test
  @DisplayName("personal에서 구글 키가 비었거나 풀리지 않은 자리표시자면 시작하지 않는다")
  void personalWithoutGoogleKeysDoesNotStart() {
    assertThatThrownBy(
            () ->
                config.clientRegistrationRepository(
                    properties("${GOOGLE_CLIENT_ID}", "secret"), ReleaseMode.PERSONAL))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("GOOGLE_CLIENT_ID");
    assertThatThrownBy(
            () ->
                config.clientRegistrationRepository(
                    properties("google-id", "${GOOGLE_CLIENT_SECRET}"), ReleaseMode.PERSONAL))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () ->
                config.clientRegistrationRepository(
                    properties("google-id", " "), ReleaseMode.PERSONAL))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  @DisplayName("public은 구글 키를 시작 때 검사하지 않는다")
  void publicDoesNotRequireGoogle() {
    ClientRegistrationRepository repo =
        config.clientRegistrationRepository(
            properties("${GOOGLE_CLIENT_ID}", "secret"), ReleaseMode.PUBLIC);

    assertThat(repo.findByRegistrationId("kakao")).isNotNull();
  }

  private static OAuth2ClientProperties properties(String googleId, String googleSecret) {
    OAuth2ClientProperties properties = new OAuth2ClientProperties();
    OAuth2ClientProperties.Registration google = new OAuth2ClientProperties.Registration();
    google.setClientId(googleId);
    google.setClientSecret(googleSecret);
    google.setAuthorizationGrantType("authorization_code");
    google.setRedirectUri("{baseUrl}/login/oauth2/code/{registrationId}");
    properties.getRegistration().put("google", google);
    OAuth2ClientProperties.Registration kakao = new OAuth2ClientProperties.Registration();
    kakao.setClientId("kakao-id");
    kakao.setClientSecret("kakao-secret");
    kakao.setAuthorizationGrantType("authorization_code");
    kakao.setRedirectUri("{baseUrl}/login/oauth2/code/{registrationId}");
    kakao.setProvider("kakao");
    properties.getRegistration().put("kakao", kakao);
    OAuth2ClientProperties.Provider kakaoProvider = new OAuth2ClientProperties.Provider();
    kakaoProvider.setAuthorizationUri("https://kauth.example.com/oauth/authorize");
    kakaoProvider.setTokenUri("https://kauth.example.com/oauth/token");
    kakaoProvider.setUserInfoUri("https://kapi.example.com/v2/user/me");
    kakaoProvider.setUserNameAttribute("id");
    properties.getProvider().put("kakao", kakaoProvider);
    return properties;
  }
}
