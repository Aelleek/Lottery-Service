package com.lottery.lottery_service.pension.web;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.web.RequestSubject;
import com.lottery.lottery_service.pension.record.PensionRecordQuery;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 연금복권 내 기록 조회 {@code GET /api/v1/me/pension/records}(12 5·9절). 주체는 세션에서만 구하고 응답은 캐시하지 않는다. */
@RestController
@ConditionalOnProperty(prefix = "lottery.api-v1", name = "enabled", havingValue = "true")
public class PensionRecordController {

  private static final int MAX_CURSOR = 4096;

  private final PensionRecordQuery records;
  private final Clock clock;

  /** 컨트롤러를 만든다. */
  public PensionRecordController(PensionRecordQuery records, Clock clock) {
    this.records = records;
    this.clock = clock;
  }

  /** 회원 본인의 기록 한 쪽. */
  @GetMapping("/api/v1/me/pension/records")
  public ResponseEntity<Page> list(
      Authentication auth,
      @RequestParam(name = "round", required = false) Integer round,
      @RequestParam(name = "purchased", required = false) Boolean purchased,
      @RequestParam(name = "cursor", required = false) String cursor) {
    RequestSubject subject = RequestSubject.member(auth);
    if ((round != null && round < 1) || (cursor != null && cursor.length() > MAX_CURSOR)) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "조회 조건을 확인해 주세요.");
    }
    PensionRecordQuery.Page page = records.list(subject.subjectId(), round, purchased, cursor);
    List<Item> items =
        page.items().stream()
            .map(
                i ->
                    new Item(
                        i.recordId(),
                        i.round(),
                        PensionResultController.Ticket.of(i.ticket()),
                        i.recommended(),
                        i.purchased(),
                        Long.toString(i.version()),
                        i.rank() == null ? null : i.rank().name()))
            .toList();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new Page(
                page.round(),
                page.resultState() == null ? null : page.resultState().name(),
                items,
                page.nextCursor(),
                clock.instant()));
  }

  /**
   * 기록 한 줄(openapi {@code PensionRecordPage.items}).
   *
   * @param recordId 기록 외부 ID
   * @param round 회차
   * @param ticket 번호
   * @param recommended 추천받은 번호인지
   * @param purchased 구매 표시가 있는지
   * @param version 버전(십진 문자열)
   * @param rank 등수. 게시 전이면 {@code null}
   */
  public record Item(
      UUID recordId,
      int round,
      PensionResultController.Ticket ticket,
      boolean recommended,
      boolean purchased,
      String version,
      String rank) {}

  /**
   * openapi {@code PensionRecordPage}.
   *
   * @param round 고른 회차
   * @param resultState 결과 상태
   * @param items 기록
   * @param nextCursor 다음 쪽 cursor
   * @param serverTime 서버 시각
   */
  public record Page(
      int round, String resultState, List<Item> items, String nextCursor, Instant serverTime) {}
}
