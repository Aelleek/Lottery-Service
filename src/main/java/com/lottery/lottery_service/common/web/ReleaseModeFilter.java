package com.lottery.lottery_service.common.web;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * 개인 사용 릴리스({@code personal})에서 꺼진 기능의 경로를 404로 답한다(11 3절). 보안 필터보다 먼저 돌아 세션과 DB를 읽지 않는다. 꺼지는 것:
 * 카카오·네이버 로그인 시작과 콜백, 비회원 자격과 비회원 API, 비회원 귀속 가져오기, 수신 번호 인증과 알림 설정, 관리자 수동 다시 보내기.
 */
public class ReleaseModeFilter extends OncePerRequestFilter {

  private static final List<Pattern> PERSONAL_OFF =
      List.of(
          Pattern.compile("^/oauth2/authorization/(kakao|naver)(/.*)?$"),
          Pattern.compile("^/login/oauth2/code/(kakao|naver)(/.*)?$"),
          Pattern.compile("^/api/v1/guest-credentials/?$"),
          Pattern.compile("^/api/v1/guest(/.*)?$"),
          Pattern.compile("^/api/v1/me/guest-claims(/.*)?$"),
          Pattern.compile("^/api/v1/me/notification-verifications(/.*)?$"),
          Pattern.compile("^/api/v1/me/notification-preference/?$"),
          Pattern.compile("^/api/v1/admin/rounds/[^/]+/notification-dispatches/?$"));

  private final boolean personal;
  private final HandlerExceptionResolver errors;

  /** 실행 모드와 오류 응답기로 필터를 만든다. {@code personal}이 거짓이면 아무것도 막지 않는다. */
  public ReleaseModeFilter(boolean personal, HandlerExceptionResolver errors) {
    this.personal = personal;
    this.errors = errors;
  }

  /** 개인 사용 릴리스에서 꺼진 경로인지. 경로는 퍼센트 인코딩을 풀고 세미콜론 내용을 뺀 값이다. */
  static boolean off(String path) {
    String lower = path.toLowerCase(Locale.ROOT);
    return PERSONAL_OFF.stream().anyMatch(p -> p.matcher(lower).matches());
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    if (personal && off(RequestPaths.of(request))) {
      SecurityHeaders.apply(request, response);
      errors.resolveException(
          request, response, null, new BusinessException(ErrorCode.NOT_FOUND, "찾을 수 없습니다."));
      return;
    }
    chain.doFilter(request, response);
  }
}
