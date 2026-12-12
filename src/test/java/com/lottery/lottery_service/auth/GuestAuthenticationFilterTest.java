package com.lottery.lottery_service.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lottery.lottery_service.account.GuestCredentialStore;
import com.lottery.lottery_service.account.GuestIssueService;
import com.lottery.lottery_service.account.GuestSubject;
import com.lottery.lottery_service.account.MemberLogin;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;

class GuestAuthenticationFilterTest {

  private static final String COOKIE = "__Host-lottery_guest";

  private final GuestCredentialStore credentials = mock(GuestCredentialStore.class);
  private final GuestIssueService issuer = mock(GuestIssueService.class);
  private final GuestAuthenticationFilter filter =
      new GuestAuthenticationFilter(credentials, issuer);
  private final GuestSubject guest =
      new GuestSubject(21, UUID.randomUUID(), Instant.parse("2027-01-01T00:00:00Z"));

  @BeforeEach
  void setUp() {
    SecurityContextHolder.clearContext();
    when(issuer.cookieName()).thenReturn(COOKIE);
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  @Test
  @DisplayName("회원 세션이 없고 비회원 쿠키가 유효하면 비회원 주체를 요청 주체로 둔다")
  void setsGuestPrincipal() throws Exception {
    when(credentials.resolve("good")).thenReturn(Optional.of(guest));

    Authentication auth = run(request("good"));

    assertThat(auth).isNotNull();
    assertThat(auth.getPrincipal()).isEqualTo(GuestPrincipal.of(guest));
    assertThat(auth.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_GUEST");
  }

  @Test
  @DisplayName("비회원 쿠키가 없거나 유효하지 않으면 로그인하지 않은 요청으로 이어 간다")
  void continuesAnonymousWithoutValidCookie() throws Exception {
    when(credentials.resolve("bad")).thenReturn(Optional.empty());

    assertThat(run(request("bad"))).isNull();
    SecurityContextHolder.clearContext();
    assertThat(run(new MockHttpServletRequest("GET", "/api/v1/session"))).isNull();
    verify(credentials).resolve("bad");
  }

  @Test
  @DisplayName("회원 세션이 있으면 비회원 쿠키가 같이 와도 회원 주체를 그대로 두고 쿠키를 읽지 않는다")
  void keepsMemberOverGuestCookie() throws Exception {
    MemberPrincipal member =
        MemberPrincipal.of(
            new MemberLogin(7, UUID.randomUUID(), 11, UUID.randomUUID(), 0, false),
            OAuthProvider.GOOGLE);
    OAuth2AuthenticationToken memberAuth =
        new OAuth2AuthenticationToken(member, member.getAuthorities(), "google");
    SecurityContextHolder.getContext().setAuthentication(memberAuth);

    Authentication auth = run(request("good"));

    assertThat(auth).isSameAs(memberAuth);
    verify(credentials, never()).resolve(any());
  }

  private static MockHttpServletRequest request(String token) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/session");
    request.setCookies(new Cookie(COOKIE, token));
    return request;
  }

  private Authentication run(MockHttpServletRequest request) throws Exception {
    filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
    return SecurityContextHolder.getContext().getAuthentication();
  }
}
