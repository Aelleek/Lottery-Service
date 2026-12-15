package com.lottery.lottery_service.result.publish;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;

/** 격리 결과 기각 명령의 종료 코드(07 7절). 기각 자체는 {@code ResultPublisherMySqlTest}가 확인한다. */
class QuarantineRejectCommandTest {

  private static final UUID ID = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e");

  private final ResultPublisher publisher = mock(ResultPublisher.class);

  @Test
  @DisplayName("기각하면 0, 격리된 결과가 아니면 1이다")
  void exitCodes() {
    when(publisher.rejectQuarantined(ID)).thenReturn(1200);
    assertThat(command(" " + ID + " ").execute()).isZero();

    when(publisher.rejectQuarantined(ID))
        .thenThrow(new BusinessException(ErrorCode.NOT_FOUND, "x"));
    assertThat(command(ID.toString()).execute()).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "1200",
        "0f8fad5b-d9cb-469f-a165-70867728950",
        "0f8fad5bd9cb469fa16570867728950e"
      })
  @DisplayName("ID 형식이 틀리면 부르지 않고 2다")
  void rejectsBadId(String id) {
    assertThat(command(id).execute()).isEqualTo(2);
    verifyNoInteractions(publisher);
  }

  private QuarantineRejectCommand command(String id) {
    return new QuarantineRejectCommand(publisher, mock(ConfigurableApplicationContext.class), id);
  }
}
