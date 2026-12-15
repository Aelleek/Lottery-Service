package com.lottery.lottery_service.result.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lottery.lottery_service.result.publish.ReceiveOutcome;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;

/** 과거 결과 채우기 명령의 범위 읽기와 종료 코드(Q21). 채우기 자체는 {@code ResultBackfillMySqlTest}가 확인한다. */
class ResultBackfillCommandTest {

  private final ResultBackfill backfill = mock(ResultBackfill.class);

  @Test
  @DisplayName("모두 넣으면 0, 넣지 못한 회차가 있으면 1이다")
  void exitCodes() throws Exception {
    when(backfill.run(1, 1249))
        .thenReturn(
            new ResultBackfill.Report(125, Map.of(ReceiveOutcome.PUBLISHED, 1249), List.of()));
    when(backfill.run(1, 2))
        .thenReturn(
            new ResultBackfill.Report(
                1,
                Map.of(ReceiveOutcome.PUBLISHED, 1),
                List.of(new ResultBackfill.Failure(2, "NOT_ANNOUNCED"))));

    assertThat(command(" 1-1249 ").execute()).isZero();
    assertThat(command("1-2").execute()).isEqualTo(1);
    verify(backfill).run(1, 1249);
  }

  @Test
  @DisplayName("격리된 회차가 있으면 1이다")
  void quarantineIsNotClean() throws Exception {
    when(backfill.run(5, 5))
        .thenReturn(new ResultBackfill.Report(1, Map.of(ReceiveOutcome.QUARANTINED, 1), List.of()));

    assertThat(command("5-5").execute()).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "1249", "0-10", "10-1", "1-5001", "-1-3", "1 - 3", "a-b", "1-100000"})
  @DisplayName("범위가 틀리면 부르지 않고 2다")
  void rejectsBadRange(String range) throws Exception {
    assertThat(command(range).execute()).isEqualTo(2);
    verifyNoInteractions(backfill);
  }

  private ResultBackfillCommand command(String range) {
    return new ResultBackfillCommand(backfill, mock(ConfigurableApplicationContext.class), range);
  }
}
