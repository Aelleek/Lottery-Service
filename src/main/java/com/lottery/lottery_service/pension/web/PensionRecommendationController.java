package com.lottery.lottery_service.pension.web;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.web.CanonicalUuid;
import com.lottery.lottery_service.common.web.RequestSubject;
import com.lottery.lottery_service.pension.recommendation.PensionRecommendationService;
import com.lottery.lottery_service.pension.recommendation.PensionTicketGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 연금복권 추천 {@code POST /api/v1/pension/recommendations}(12 4·9절). 회원만 쓴다. 응답은 캐시하지 않는다. */
@RestController
@ConditionalOnProperty(prefix = "lottery.api-v1", name = "enabled", havingValue = "true")
public class PensionRecommendationController {

  private final PensionRecommendationService recommendations;
  private final Clock clock;

  /** 컨트롤러를 만든다. */
  public PensionRecommendationController(
      PensionRecommendationService recommendations, Clock clock) {
    this.recommendations = recommendations;
    this.clock = clock;
  }

  /** 5장을 추천한다. */
  @PostMapping("/api/v1/pension/recommendations")
  public ResponseEntity<Success> recommend(
      Authentication auth,
      @RequestHeader("X-Command-Token") String commandToken,
      @RequestHeader("Idempotency-Key") String idempotencyKey,
      @RequestBody Input input) {
    RequestSubject subject = RequestSubject.member(auth);
    if (input.round() == null
        || input.round() < 1
        || input.mode() == null
        || commandToken.length() > 4096) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "입력을 확인해 주세요.");
    }
    PensionTicketGenerator.Mode mode;
    UUID key;
    try {
      mode = PensionTicketGenerator.Mode.valueOf(input.mode());
      key = CanonicalUuid.parse(idempotencyKey);
    } catch (IllegalArgumentException e) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "입력 형식을 확인해 주세요.");
    }
    PensionRecommendationService.Recommended result =
        recommendations.recommend(
            subject.subjectId(), subject.subjectPublicId(), commandToken, key, input.round(), mode);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new Success(result.operationId(), "SUCCEEDED", result.data(), clock.instant()));
  }

  /**
   * 요청 본문(openapi {@code PensionRecommendationInput}).
   *
   * @param round 화면이 본 판매 회차
   * @param mode SEPARATE 또는 SET
   */
  public record Input(Integer round, String mode) {}

  /**
   * 응답(openapi {@code PensionRecommendationSuccess}).
   *
   * @param operationId 명령 ID
   * @param status SUCCEEDED
   * @param data 5장
   * @param serverTime 서버 시각
   */
  public record Success(
      UUID operationId,
      String status,
      PensionRecommendationService.Data data,
      Instant serverTime) {}
}
