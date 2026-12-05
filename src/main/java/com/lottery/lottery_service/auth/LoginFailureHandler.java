package com.lottery.lottery_service.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.web.util.HtmlUtils;

/**
 * 소셜 로그인이 실패하면 첫 화면으로 보낸다. 재인증이 실패하거나 취소되면 기다리던 재인증만 지우고 세션은 그대로 둔다(03 6.3). 오류 원문은 주소에 싣지 않는다. 개인
 * 사용 릴리스의 허용 목록 밖 계정이면 거절 화면에 방금 로그인한 그 계정의 ID를 보여 준다(11 4절).
 */
public class LoginFailureHandler implements AuthenticationFailureHandler {

  @Override
  public void onAuthenticationFailure(
      HttpServletRequest request, HttpServletResponse response, AuthenticationException exception)
      throws IOException {
    HttpSession session = request.getSession(false);
    boolean reauth = Reauthentication.pending(session).isPresent();
    Reauthentication.clear(session);
    if (exception instanceof OAuth2AuthenticationException oauth
        && MemberOAuth2UserService.NOT_ALLOWED.equals(oauth.getError().getErrorCode())
        && request.getAttribute(MemberOAuth2UserService.DENIED_ACCOUNT) instanceof String account) {
      deny(response, account);
      return;
    }
    response.sendRedirect(
        request.getContextPath() + (reauth ? "/?reauth=failed" : "/?login=failed"));
  }

  private static void deny(HttpServletResponse response, String account) throws IOException {
    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
    response.setContentType(MediaType.TEXT_HTML_VALUE);
    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
    response.setHeader("Cache-Control", "no-store");
    response
        .getWriter()
        .write(
            "<!doctype html><html lang=\"ko\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
                + "<title>허용되지 않은 계정</title></head><body>"
                + "<h1>허용되지 않은 계정입니다</h1>"
                + "<p>이 계정의 ID: <code>"
                + HtmlUtils.htmlEscape(account)
                + "</code></p>"
                + "<p>서비스 운영자에게 이 ID를 알려 주세요.</p>"
                + "<p><a href=\"/\">첫 화면으로</a></p></body></html>");
  }
}
