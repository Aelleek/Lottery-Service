package com.lottery.lottery_service.pension.web;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.pension.round.PensionRoundStore;
import java.time.Clock;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/v1/pension/context}: 연금복권 판매 회차와 추천 가능 여부(12 3·9절). 일정이 없으면 503 {@code
 * SCHEDULE_UNAVAILABLE}.
 */
@RestController
@ConditionalOnProperty(prefix = "lottery.api-v1", name = "enabled", havingValue = "true")
public class PensionContextController {

  private final PensionRoundStore rounds;
  private final Clock clock;

  /** 컨트롤러를 만든다. */
  public PensionContextController(PensionRoundStore rounds, Clock clock) {
    this.rounds = rounds;
    this.clock = clock;
  }

  /** 판매 회차 상태. */
  @GetMapping("/api/v1/pension/context")
  public ContextResponse context() {
    Instant now = clock.instant();
    PensionRoundStore.Context context =
        rounds
            .context(now)
            .orElseThrow(
                () -> new BusinessException(ErrorCode.SCHEDULE_UNAVAILABLE, "회차 일정을 확인할 수 없습니다."));
    return new ContextResponse(
        context.currentRound(),
        context.salesCloseAt(),
        context.recommendationOpen(),
        context.nextOpenAt(),
        now);
  }

  /**
   * openapi {@code PensionContext}.
   *
   * @param currentRound 판매 회차
   * @param salesCloseAt 판매 마감
   * @param recommendationOpen 새 추천을 받는지
   * @param nextOpenAt 다음 개시 시각
   * @param serverTime 서버 시각
   */
  public record ContextResponse(
      int currentRound,
      Instant salesCloseAt,
      boolean recommendationOpen,
      Instant nextOpenAt,
      Instant serverTime) {}
}
