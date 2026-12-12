package com.lottery.lottery_service.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientProperties;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientPropertiesMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;

/**
 * 소셜 로그인 제공자 등록. 개인 사용 릴리스({@code personal})에서는 설정에 키가 있어도 구글만 등록한다(11 3절, D-065). 공개 출시는 설정의 모든
 * 제공자를 등록한다(Boot 기본과 같음).
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class OAuthClientRegistrationConfig {

  /** 개인 사용 릴리스에서 등록하는 제공자. */
  static final Set<String> PERSONAL_PROVIDERS = Set.of("google");

  /** 실행 모드에 맞춘 제공자 등록. {@code personal}인데 구글 설정이 없으면 시작하지 않는다. */
  @Bean
  public ClientRegistrationRepository clientRegistrationRepository(
      OAuth2ClientProperties properties, ReleaseMode mode) {
    List<ClientRegistration> registrations =
        new ArrayList<>(
            new OAuth2ClientPropertiesMapper(properties).asClientRegistrations().values());
    if (mode.personal()) {
      registrations.removeIf(r -> !PERSONAL_PROVIDERS.contains(r.getRegistrationId()));
      requireGoogle(registrations);
    }
    return new InMemoryClientRegistrationRepository(registrations);
  }

  private static void requireGoogle(List<ClientRegistration> registrations) {
    boolean ready =
        registrations.stream()
            .anyMatch(
                r ->
                    "google".equals(r.getRegistrationId())
                        && configured(r.getClientId())
                        && configured(r.getClientSecret()));
    if (!ready) {
      throw new IllegalStateException(
          "personal mode requires google client-id and client-secret"
              + " (GOOGLE_CLIENT_ID, GOOGLE_CLIENT_SECRET or config/oauth-client.yml)");
    }
  }

  private static boolean configured(String value) {
    return value != null && !value.isBlank() && !value.contains("${");
  }
}
