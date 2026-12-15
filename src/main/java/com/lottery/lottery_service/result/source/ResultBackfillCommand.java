package com.lottery.lottery_service.result.source;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

/**
 * 과거 회차 결과를 채우는 서버 관리 명령(Q21). {@code --lottery.result.backfill=1-1249}처럼 회차 범위를 주면 {@link
 * ResultBackfill}로 채우고 끝난다. 종료 코드는 모두 넣었으면 0, 넣지 못했거나 격리된 회차가 있으면 1, 범위가 틀리면 2다. 웹 서버와 주기 작업은 켜지지
 * 않는다({@code ServerCommandEnvironment}).
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "lottery.result", name = "backfill")
public class ResultBackfillCommand implements ApplicationRunner {

  /** 한 번에 채울 수 있는 회차 수 상한. */
  static final int MAX_ROUNDS = 5_000;

  private static final Pattern RANGE = Pattern.compile("([1-9][0-9]{0,4})-([1-9][0-9]{0,4})");

  private final ResultBackfill backfill;
  private final ConfigurableApplicationContext context;
  private final String range;

  /** 명령을 만든다. */
  public ResultBackfillCommand(
      ResultBackfill backfill,
      ConfigurableApplicationContext context,
      @Value("${lottery.result.backfill}") String range) {
    this.backfill = backfill;
    this.context = context;
    this.range = range;
  }

  @Override
  public void run(ApplicationArguments args) throws InterruptedException {
    int code = execute();
    System.exit(SpringApplication.exit(context, () -> code));
  }

  /** 범위를 읽어 채우고 종료 코드를 준다. */
  public int execute() throws InterruptedException {
    Matcher m = RANGE.matcher(range == null ? "" : range.strip());
    if (!m.matches()) {
      log.error("result backfill range must look like 1-1249");
      return 2;
    }
    int from = Integer.parseInt(m.group(1));
    int to = Integer.parseInt(m.group(2));
    if (from > to || to - from + 1 > MAX_ROUNDS) {
      log.error("result backfill range must be ascending and at most {} rounds", MAX_ROUNDS);
      return 2;
    }
    ResultBackfill.Report report = backfill.run(from, to);
    List<ResultBackfill.Failure> stopped = new ArrayList<>();
    for (ResultBackfill.Failure failure : report.failures()) {
      if ("STOPPED".equals(failure.reason())) {
        stopped.add(failure);
      } else {
        log.warn("result backfill skipped round={} reason={}", failure.roundNo(), failure.reason());
      }
    }
    if (!stopped.isEmpty()) {
      log.warn(
          "result backfill stopped before rounds {}-{} count={}",
          stopped.get(0).roundNo(),
          stopped.get(stopped.size() - 1).roundNo(),
          stopped.size());
    }
    return report.clean() ? 0 : 1;
  }
}
