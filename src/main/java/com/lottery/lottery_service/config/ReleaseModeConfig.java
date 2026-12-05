package com.lottery.lottery_service.config;

import java.util.Locale;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** 실행 모드를 빈으로 두고 시작할 때 로그에 남긴다(11 2절). */
@Slf4j
@Configuration
public class ReleaseModeConfig {

  /** 설정의 실행 모드. */
  @Bean
  public ReleaseMode releaseMode(Environment env) {
    ReleaseMode mode = ReleaseMode.of(env);
    log.info("release mode: {}", mode.name().toLowerCase(Locale.ROOT));
    return mode;
  }
}
