package com.lottery.lottery_service.config;

import java.util.Locale;
import org.springframework.core.env.Environment;

/** 실행 모드(11 2절). {@code personal}은 개인 사용 릴리스, {@code public}은 공개 출시다. 설정이 없으면 {@code public}이다. */
public enum ReleaseMode {
  /** 개인 사용 릴리스. 허용 목록 밖 가입, 비회원, 알림톡 등을 끈다. */
  PERSONAL,
  /** 공개 출시. */
  PUBLIC;

  /** 설정 키. 환경 변수로는 {@code LOTTERY_RELEASE_MODE}. */
  public static final String PROPERTY = "lottery.release-mode";

  /**
   * 설정에서 모드를 읽는다.
   *
   * @throws IllegalStateException 모르는 값이면. 잘못 적은 모드로 뜨지 않게 한다
   */
  public static ReleaseMode of(Environment env) {
    String value = env.getProperty(PROPERTY, "public").trim().toLowerCase(Locale.ROOT);
    return switch (value) {
      case "personal" -> PERSONAL;
      case "public" -> PUBLIC;
      default -> throw new IllegalStateException("unknown " + PROPERTY + ": personal or public");
    };
  }

  /** 개인 사용 릴리스인지. */
  public boolean personal() {
    return this == PERSONAL;
  }
}
