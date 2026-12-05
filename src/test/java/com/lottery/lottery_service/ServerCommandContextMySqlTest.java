package com.lottery.lottery_service;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.account.withdrawal.RestoreReplay;
import com.lottery.lottery_service.admin.AdminGrants;
import com.lottery.lottery_service.support.MySqlContainerSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.web.SecurityFilterChain;

/**
 * 서버 관리 명령은 웹 서버 없이 뜬다({@code config.ServerCommandEnvironment}). 웹 전용 설정이 없어도 앱 컨텍스트가 만들어지는지 실제
 * MySQL로 확인한다. 명령 자체는 끝나며 프로세스를 끝내므로 여기서는 명령 값 없이 같은 모드로만 띄운다.
 */
class ServerCommandContextMySqlTest extends MySqlContainerSupport {

  @Test
  @DisplayName("웹 서버 없는 모드로 앱 컨텍스트가 만들어지고, 명령이 쓰는 빈은 있고 웹 보안 설정은 없다")
  void startsWithoutWebServer() throws Exception {
    String db = "server_command";
    recreateDatabase(db);
    try (ConfigurableApplicationContext context =
        new SpringApplicationBuilder(LotteryApplication.class)
            .web(WebApplicationType.NONE)
            .properties(
                "spring.datasource.url=" + databaseUrl(db),
                "spring.datasource.username=" + MYSQL.getUsername(),
                "spring.datasource.password=" + MYSQL.getPassword(),
                "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
                "spring.flyway.enabled=true",
                "lottery.worker.enabled=false")
            .run()) {
      assertThat(context.getBean(AdminGrants.class)).isNotNull();
      assertThat(context.getBean(RestoreReplay.class)).isNotNull();
      assertThat(context.getBeansOfType(SecurityFilterChain.class)).isEmpty();
    }
  }
}
