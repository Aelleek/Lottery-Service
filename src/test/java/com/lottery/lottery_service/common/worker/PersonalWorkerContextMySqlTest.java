package com.lottery.lottery_service.common.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** {@code docker-compose.personal.yml}과 같은 조합(personal, 워커 켬, 웹)으로 앱이 뜨고 주기 작업이 등록되는지 본다. */
@SpringBootTest
class PersonalWorkerContextMySqlTest extends MySqlContainerSupport {

  private static final String DB = "personal_worker";

  @Autowired private ApplicationContext context;
  @Autowired private List<ScheduledTaskHolder> holders;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) throws SQLException {
    recreateDatabase(DB);
    registry.add("spring.datasource.url", () -> databaseUrl(DB));
    registry.add("spring.datasource.username", MYSQL::getUsername);
    registry.add("spring.datasource.password", MYSQL::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
    registry.add("spring.flyway.enabled", () -> "true");
    registry.add("spring.session.jdbc.initialize-schema", () -> "never");
    registry.add("lottery.api-v1.enabled", () -> "true");
    registry.add("lottery.worker.enabled", () -> "true");
    registry.add("lottery.release-mode", () -> "personal");
    registry.add("lottery.pension-api.base-url", () -> "http://127.0.0.1:9");
    registry.add("lottery.deletion-journal.path", () -> "./build/personal-worker/journal.jsonl");
    registry.add("lottery.access.allowed[0].provider", () -> "google");
    registry.add("lottery.access.allowed[0].provider-user-id", () -> "104400000000000000001");
    registry.add("lottery.access.allowed[0].display-name", () -> "주인");
    String prefix = "spring.security.oauth2.client.registration.google.";
    registry.add(prefix + "client-id", () -> "fake-client");
    registry.add(prefix + "client-secret", () -> "fake-secret");
  }

  @Test
  @DisplayName("personal에 워커를 켜면 주기 작업 빈이 만들어지고 매일 정리·회차 봉인·job 실행·연금복권 회차 계획이 등록된다")
  void registersScheduledWork() {
    assertThat(context.getBeansOfType(WorkerScheduler.class)).hasSize(1);
    List<String> tasks =
        holders.stream()
            .flatMap(h -> h.getScheduledTasks().stream())
            .map(ScheduledTask::getTask)
            .map(Object::toString)
            .toList();
    assertThat(tasks)
        .anyMatch(t -> t.endsWith("WorkerScheduler.dailyHousekeeping"))
        .anyMatch(t -> t.endsWith("WorkerScheduler.sealRounds"))
        .anyMatch(t -> t.endsWith("WorkerScheduler.runJobs"))
        .anyMatch(t -> t.endsWith("PensionScheduler.planNextRound"))
        .anyMatch(t -> t.endsWith("PensionScheduler.planCollection"));
  }
}
