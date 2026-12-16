package com.lottery.lottery_service.config;

import com.lottery.lottery_service.common.web.BodySizeFilter;
import com.lottery.lottery_service.common.web.RateLimitFilter;
import com.lottery.lottery_service.common.web.ReleaseModeFilter;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** 보안 필터 체인보다 먼저 도는 요청 제한, 본문 크기 제한, 실행 모드별 경로 차단을 등록한다. 세션·DB를 읽기 전에 거른다. */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class WebFilterConfig {

  /** IP별 요청 제한. */
  @Bean
  public FilterRegistrationBean<RateLimitFilter> rateLimitFilter(
      Clock clock, @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
    FilterRegistrationBean<RateLimitFilter> bean =
        new FilterRegistrationBean<>(new RateLimitFilter(clock, errors));
    bean.setOrder(-300);
    return bean;
  }

  /** 본문 64KB 제한. */
  @Bean
  public FilterRegistrationBean<BodySizeFilter> bodySizeFilter(
      @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
    FilterRegistrationBean<BodySizeFilter> bean =
        new FilterRegistrationBean<>(new BodySizeFilter(errors));
    bean.setOrder(-250);
    return bean;
  }

  /** 개인 사용 릴리스에서 꺼진 기능의 경로를 404로 답한다(11 3절). */
  @Bean
  public FilterRegistrationBean<ReleaseModeFilter> releaseModeFilter(
      ReleaseMode mode, @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
    FilterRegistrationBean<ReleaseModeFilter> bean =
        new FilterRegistrationBean<>(new ReleaseModeFilter(mode.personal(), errors));
    bean.setOrder(-200);
    return bean;
  }
}
