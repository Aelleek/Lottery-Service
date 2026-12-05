package com.lottery.lottery_service.pension.web;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.error.ErrorDetails;
import com.lottery.lottery_service.common.error.FieldErrorDetail;
import com.lottery.lottery_service.common.web.CanonicalUuid;
import com.lottery.lottery_service.common.web.RequestSubject;
import com.lottery.lottery_service.pension.domain.InvalidPensionNumberException;
import com.lottery.lottery_service.pension.domain.PensionNumber;
import com.lottery.lottery_service.pension.record.PensionPurchaseCommandService;
import com.lottery.lottery_service.pension.record.PensionRecordStore;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 연금복권 구매 등록 {@code POST /api/v1/me/pension/purchases}(12 5·9절). 회원만 쓴다. 같은 요청을 다시 보내면 처음 결과를 준다.
 */
@RestController
@ConditionalOnProperty(prefix = "lottery.api-v1", name = "enabled", havingValue = "true")
public class PensionPurchaseController {

  private final PensionPurchaseCommandService purchases;
  private final Clock clock;

  /** 컨트롤러를 만든다. */
  public PensionPurchaseController(PensionPurchaseCommandService purchases, Clock clock) {
    this.purchases = purchases;
    this.clock = clock;
  }

  /** 구매 등록을 처리한다. 입력 오류는 항목 위치와 함께 400으로 답하고 번호 원문은 넣지 않는다. */
  @PostMapping("/api/v1/me/pension/purchases")
  public ResponseEntity<Success> register(
      Authentication auth,
      @RequestHeader("X-Command-Token") String commandToken,
      @RequestHeader("Idempotency-Key") String idempotencyKey,
      @RequestBody Input input) {
    RequestSubject subject = RequestSubject.member(auth);
    if (input.round() == null
        || input.round() < 1
        || input.entries() == null
        || commandToken.length() > 4096) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "입력을 확인해 주세요.");
    }
    if (input.entries().isEmpty() || input.entries().size() > PensionRecordStore.MAX_TICKETS) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "한 번에 1~50장까지 등록할 수 있습니다.");
    }
    UUID key;
    try {
      key = CanonicalUuid.parse(idempotencyKey);
    } catch (IllegalArgumentException e) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "입력 형식을 확인해 주세요.");
    }
    List<PensionPurchaseCommandService.Entry> entries = new ArrayList<>();
    List<FieldErrorDetail> errors = new ArrayList<>();
    Set<String> ids = new HashSet<>();
    for (int i = 0; i < input.entries().size(); i++) {
      EntryInput entry = input.entries().get(i);
      if (entry == null) {
        errors.add(new FieldErrorDetail("entries[" + i + "]", "REQUIRED"));
        continue;
      }
      String id = entry.clientItemId();
      if (id == null || id.isEmpty()) {
        errors.add(new FieldErrorDetail("entries[" + i + "].clientItemId", "REQUIRED"));
      } else if (id.length() > PensionPurchaseCommandService.MAX_CLIENT_ITEM_ID) {
        errors.add(new FieldErrorDetail("entries[" + i + "].clientItemId", "TOO_LONG"));
      } else if (!ids.add(id)) {
        errors.add(new FieldErrorDetail("entries[" + i + "].clientItemId", "DUPLICATE"));
      }
      PensionResultController.Ticket t = entry.ticket();
      try {
        PensionNumber ticket =
            PensionNumber.of(
                t == null || t.group() == null ? 0 : t.group(), t == null ? null : t.digits());
        entries.add(new PensionPurchaseCommandService.Entry(id, ticket));
      } catch (InvalidPensionNumberException e) {
        errors.add(new FieldErrorDetail("entries[" + i + "].ticket", "INVALID_TICKET"));
      }
    }
    if (!errors.isEmpty()) {
      throw new BusinessException(
          ErrorCode.VALIDATION_FAILED, "입력을 확인해 주세요.", ErrorDetails.fieldErrors(errors));
    }
    PensionPurchaseCommandService.Registered result =
        purchases.register(
            subject.subjectId(),
            subject.subjectPublicId(),
            commandToken,
            key,
            input.round(),
            entries);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new Success(result.operationId(), "SUCCEEDED", result.data(), clock.instant()));
  }

  /**
   * 요청 본문(openapi {@code PensionPurchaseInput}).
   *
   * @param round 회차
   * @param entries 입력 항목
   */
  public record Input(Integer round, List<EntryInput> entries) {}

  /**
   * 입력 항목.
   *
   * @param clientItemId 화면이 붙인 항목 ID
   * @param ticket 번호
   */
  public record EntryInput(String clientItemId, PensionResultController.Ticket ticket) {}

  /**
   * 응답(openapi {@code PensionPurchaseSuccess}).
   *
   * @param operationId 명령 ID
   * @param status SUCCEEDED
   * @param data 항목별 결과
   * @param serverTime 서버 시각
   */
  public record Success(
      UUID operationId,
      String status,
      PensionPurchaseCommandService.PurchaseData data,
      Instant serverTime) {}
}
