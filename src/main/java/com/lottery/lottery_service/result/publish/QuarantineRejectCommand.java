package com.lottery.lottery_service.result.publish;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.web.CanonicalUuid;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

/**
 * 승인하지 않을 격리 결과를 기각하는 서버 관리 명령(07 7절). {@code --lottery.result.reject-quarantined=<결과 ID>}로 실행하면 그
 * 격리 결과를 지우고, 회차에 남은 격리가 없으면 정리 보류를 푼다. 사고 대응으로 정리를 보류한 회차에서는 쓰지 않는다(같은 보류를 푼다). 종료 코드는 기각했으면 0,
 * 격리된 결과가 아니면 1, ID 형식이 틀리면 2다. 웹 서버와 주기 작업은 켜지지 않는다({@code ServerCommandEnvironment}).
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "lottery.result", name = "reject-quarantined")
public class QuarantineRejectCommand implements ApplicationRunner {

  private final ResultPublisher publisher;
  private final ConfigurableApplicationContext context;
  private final String resultId;

  /** 명령을 만든다. */
  public QuarantineRejectCommand(
      ResultPublisher publisher,
      ConfigurableApplicationContext context,
      @Value("${lottery.result.reject-quarantined}") String resultId) {
    this.publisher = publisher;
    this.context = context;
    this.resultId = resultId;
  }

  @Override
  public void run(ApplicationArguments args) {
    int code = execute();
    System.exit(SpringApplication.exit(context, () -> code));
  }

  /** 격리 결과를 기각하고 종료 코드를 준다. */
  public int execute() {
    UUID id;
    try {
      id = CanonicalUuid.parse(resultId == null ? null : resultId.strip());
    } catch (IllegalArgumentException e) {
      log.error("quarantined result id must be a canonical uuid");
      return 2;
    }
    try {
      int round = publisher.rejectQuarantined(id);
      log.info("quarantined result rejected round={}", round);
      return 0;
    } catch (BusinessException e) {
      log.error("no quarantined result with that id");
      return 1;
    }
  }
}
