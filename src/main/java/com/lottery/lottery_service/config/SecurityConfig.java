package com.lottery.lottery_service.config;

import com.lottery.lottery_service.account.AccountStore;
import com.lottery.lottery_service.account.GuestCredentialStore;
import com.lottery.lottery_service.account.GuestIssueService;
import com.lottery.lottery_service.account.SubjectClaimStore;
import com.lottery.lottery_service.auth.CsrfFilter;
import com.lottery.lottery_service.auth.CsrfTokens;
import com.lottery.lottery_service.auth.DiscardingAuthorizedClientRepository;
import com.lottery.lottery_service.auth.GuestAuthenticationFilter;
import com.lottery.lottery_service.auth.LoginFailureHandler;
import com.lottery.lottery_service.auth.LoginSuccessHandler;
import com.lottery.lottery_service.auth.MemberOAuth2UserService;
import com.lottery.lottery_service.auth.OAuthClientHttp;
import com.lottery.lottery_service.auth.ReauthAuthorizationRequestResolver;
import com.lottery.lottery_service.auth.SessionRevocationFilter;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.web.OriginGuard;
import com.lottery.lottery_service.common.web.SecurityHeaders;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.web.PathPatternRequestMatcherBuilderFactoryBean;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.LogoutFilter;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * 소셜 로그인과 요청별 접근 규칙을 정한다. 회원은 {@code MemberPrincipal}로 세션에, 비회원은 요청마다 자격 쿠키로 확인한다. 변경 요청의 CSRF는
 * Spring 기본 방식 대신 {@link CsrfFilter}가 서명 토큰으로 확인한다(D-051).
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfig {

  /** 응답에 붙이는 CSP(03 6.2, C-29). 인라인 스크립트·스타일을 쓰지 않는 것을 전제로 한다. */
  public static final String CONTENT_SECURITY_POLICY = SecurityHeaders.CONTENT_SECURITY_POLICY;

  private final MemberOAuth2UserService memberOAuth2UserService;
  private final AccountStore accounts;
  private final GuestCredentialStore guestCredentials;
  private final GuestIssueService guestIssuer;
  private final CsrfTokens csrfTokens;
  private final OriginGuard originGuard;
  private final HandlerExceptionResolver errors;
  private final SubjectClaimStore claims;
  private final ClientRegistrationRepository registrations;
  private final Clock clock;

  /** 보안 설정에 쓰는 구성 요소로 만든다. */
  public SecurityConfig(
      MemberOAuth2UserService memberOAuth2UserService,
      AccountStore accounts,
      GuestCredentialStore guestCredentials,
      GuestIssueService guestIssuer,
      CsrfTokens csrfTokens,
      OriginGuard originGuard,
      @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors,
      SubjectClaimStore claims,
      ClientRegistrationRepository registrations,
      Clock clock) {
    this.memberOAuth2UserService = memberOAuth2UserService;
    this.accounts = accounts;
    this.guestCredentials = guestCredentials;
    this.guestIssuer = guestIssuer;
    this.csrfTokens = csrfTokens;
    this.originGuard = originGuard;
    this.errors = errors;
    this.claims = claims;
    this.registrations = registrations;
    this.clock = clock;
  }

  /** 요청 보안 규칙. */
  @Bean
  public SecurityFilterChain filterChain(HttpSecurity http, ReleaseMode mode) throws Exception {
    http.csrf(AbstractHttpConfigurer::disable)
        .headers(
            h ->
                h.contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY))
                    .frameOptions(f -> f.deny())
                    .referrerPolicy(r -> r.policy(ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                    .httpStrictTransportSecurity(
                        hsts -> hsts.includeSubDomains(true).maxAgeInSeconds(31_536_000))
                    .addHeaderWriter(
                        new StaticHeadersWriter(
                            "Permissions-Policy", SecurityHeaders.PERMISSIONS_POLICY)))
        .authorizeHttpRequests(
            authorize ->
                authorize
                    .requestMatchers(
                        "/",
                        "/index.html",
                        "/*.html",
                        "/error",
                        "/favicon.ico",
                        "/css/**",
                        "/js/**",
                        "/images/**",
                        "/api/v1/lotto/context",
                        "/api/v1/lotto/rounds/*/result",
                        "/api/v1/lotto/check",
                        "/api/v1/pension/context",
                        "/api/v1/pension/rounds/*/result",
                        "/api/v1/pension/check",
                        "/api/v1/session",
                        "/api/v1/guest-credentials")
                    .permitAll()
                    .anyRequest()
                    .authenticated())
        .requestCache(c -> c.requestCache(pageRequestCache()))
        .exceptionHandling(
            e ->
                e.defaultAuthenticationEntryPointFor(
                        (request, response, ex) ->
                            errors.resolveException(
                                request,
                                response,
                                null,
                                new BusinessException(ErrorCode.UNAUTHENTICATED, "로그인이 필요합니다.")),
                        PathPatternRequestMatcher.withDefaults().matcher("/api/**"))
                    .defaultAccessDeniedHandlerFor(
                        (request, response, ex) ->
                            errors.resolveException(
                                request,
                                response,
                                null,
                                new BusinessException(ErrorCode.FORBIDDEN, "권한이 없습니다.")),
                        PathPatternRequestMatcher.withDefaults().matcher("/api/**")))
        .addFilterBefore(new SessionRevocationFilter(accounts, clock), LogoutFilter.class)
        .addFilterBefore(
            new GuestAuthenticationFilter(guestCredentials, guestIssuer, !mode.personal()),
            LogoutFilter.class)
        .addFilterBefore(new CsrfFilter(csrfTokens, originGuard, errors), LogoutFilter.class)
        .oauth2Login(
            oauth2 ->
                oauth2
                    .loginPage("/")
                    .authorizedClientRepository(new DiscardingAuthorizedClientRepository())
                    .authorizationEndpoint(
                        a ->
                            a.authorizationRequestResolver(
                                new ReauthAuthorizationRequestResolver(registrations)))
                    .tokenEndpoint(
                        t ->
                            t.accessTokenResponseClient(
                                OAuthClientHttp.tokenClient(OAuthClientHttp.TIMEOUT)))
                    .userInfoEndpoint(u -> u.userService(memberOAuth2UserService))
                    .successHandler(
                        new LoginSuccessHandler(guestCredentials, guestIssuer, claims, clock))
                    .failureHandler(new LoginFailureHandler()))
        .logout(
            logout ->
                logout
                    .logoutRequestMatcher(
                        PathPatternRequestMatcher.withDefaults()
                            .matcher(HttpMethod.POST, "/logout"))
                    .logoutSuccessUrl("/")
                    .invalidateHttpSession(true)
                    .deleteCookies("__Host-lottery_session", "lottery_session"));
    return http.build();
  }

  /** {@code requestMatchers(String...)}가 MVC 매처 대신 경로 패턴 매처를 쓰게 한다. */
  @Bean
  public static PathPatternRequestMatcherBuilderFactoryBean pathPatternRequestMatcherBuilder() {
    return new PathPatternRequestMatcherBuilderFactoryBean();
  }

  /**
   * 방화벽(StrictHttpFirewall)이 거른 요청(경로의 {@code ;}, 인코딩한 {@code /} 등)도 openapi 오류 형식 400으로 답한다. 기본
   * 처리기는 본문 없이 400을 준다.
   */
  @Bean
  public RequestRejectedHandler requestRejectedHandler() {
    return (request, response, ex) -> {
      SecurityHeaders.apply(request, response);
      errors.resolveException(
          request,
          response,
          null,
          new BusinessException(ErrorCode.VALIDATION_FAILED, "요청 형식을 확인해 주세요."));
    };
  }

  private static HttpSessionRequestCache pageRequestCache() {
    HttpSessionRequestCache cache = new HttpSessionRequestCache();
    cache.setRequestMatcher(
        new NegatedRequestMatcher(PathPatternRequestMatcher.withDefaults().matcher("/api/**")));
    cache.setCreateSessionAllowed(false);
    return cache;
  }
}
