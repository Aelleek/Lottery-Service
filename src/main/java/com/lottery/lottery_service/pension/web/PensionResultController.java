package com.lottery.lottery_service.pension.web;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.error.ErrorDetails;
import com.lottery.lottery_service.common.error.FieldErrorDetail;
import com.lottery.lottery_service.pension.domain.InvalidPensionNumberException;
import com.lottery.lottery_service.pension.domain.PensionNumber;
import com.lottery.lottery_service.pension.domain.PensionRank;
import com.lottery.lottery_service.pension.result.PensionResultQuery;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 인증 없이 쓰는 연금복권 결과 API(12 6.3·9절): {@code GET /api/v1/pension/rounds/{round}/result}와 {@code POST
 * /api/v1/pension/check}. 즉시 확인은 입력 번호를 저장하거나 로그에 남기지 않는다.
 */
@RestController
@ConditionalOnProperty(prefix = "lottery.api-v1", name = "enabled", havingValue = "true")
public class PensionResultController {

  /** 즉시 확인 한 번의 최대 장 수. */
  public static final int MAX_CHECK = 20;

  private static final List<Prize> PRIZES =
      Arrays.stream(PensionRank.values())
          .filter(PensionRank::wins)
          .map(r -> new Prize(r.name(), r.label(), r.prize()))
          .toList();

  private final PensionResultQuery results;

  /** 컨트롤러를 만든다. */
  public PensionResultController(PensionResultQuery results) {
    this.results = results;
  }

  /** 회차 결과. 회차 행이 없으면 404. */
  @GetMapping("/api/v1/pension/rounds/{round}/result")
  public ResultResponse result(@PathVariable("round") int round) {
    if (round < 1) {
      throw invalid("round", "회차는 1 이상이어야 합니다.");
    }
    PensionResultQuery.RoundResult result =
        results
            .find(round)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "회차를 찾을 수 없습니다."));
    return new ResultResponse(
        result.round(),
        result.state().name(),
        result.drawAt(),
        result.revision(),
        result.winning() == null ? null : Ticket.of(result.winning().first()),
        result.winning() == null ? null : result.winning().bonusDigits(),
        result.source(),
        result.apiConfirmedAt(),
        PRIZES);
  }

  /** 저장하지 않는 즉시 확인. 회차 행이 없으면 400. 발표 전이면 등수 없이 상태만 준다. */
  @PostMapping("/api/v1/pension/check")
  public CheckResponse check(@RequestBody CheckRequest request) {
    if (request.round() == null || request.round() < 1) {
      throw invalid("round", "회차가 필요합니다.");
    }
    if (request.tickets() == null
        || request.tickets().isEmpty()
        || request.tickets().size() > MAX_CHECK) {
      throw invalid("tickets", "번호는 1~20장이어야 합니다.");
    }
    List<PensionNumber> tickets = new ArrayList<>();
    for (int i = 0; i < request.tickets().size(); i++) {
      Ticket t = request.tickets().get(i);
      try {
        tickets.add(
            PensionNumber.of(
                t == null || t.group() == null ? 0 : t.group(), t == null ? null : t.digits()));
      } catch (InvalidPensionNumberException e) {
        throw invalid("tickets[" + i + "]", e.getMessage());
      }
    }
    PensionResultQuery.RoundResult result =
        results.find(request.round()).orElseThrow(() -> invalid("round", "확인할 수 없는 회차입니다."));
    List<CheckItem> items = new ArrayList<>();
    for (PensionNumber ticket : tickets) {
      items.add(
          new CheckItem(
              Ticket.of(ticket),
              result.winning() == null ? null : result.winning().rank(ticket).name()));
    }
    return new CheckResponse(request.round(), result.state().name(), items);
  }

  private static BusinessException invalid(String path, String reason) {
    return new BusinessException(
        ErrorCode.VALIDATION_FAILED,
        reason,
        ErrorDetails.fieldErrors(List.of(new FieldErrorDetail(path, reason))));
  }

  /**
   * openapi {@code PensionTicket}.
   *
   * @param group 조
   * @param digits 6자리
   */
  public record Ticket(Integer group, String digits) {

    /** 도메인 번호로 만든다. */
    public static Ticket of(PensionNumber number) {
      return new Ticket(number.group(), number.digits());
    }
  }

  /**
   * 등수표 한 줄.
   *
   * @param rank 등수
   * @param label 등수 이름
   * @param prize 1장 당첨금(세전)
   */
  public record Prize(String rank, String label, String prize) {}

  /**
   * openapi {@code PensionResult}.
   *
   * @param round 회차
   * @param state 상태
   * @param drawAt 추첨 예정 시각
   * @param publishedRevision 게시본 revision
   * @param first 1등 번호
   * @param bonusDigits 보너스 6자리
   * @param source 출처
   * @param apiConfirmedAt 원천 확인 시각
   * @param prizes 등수표
   */
  public record ResultResponse(
      int round,
      String state,
      Instant drawAt,
      Integer publishedRevision,
      Ticket first,
      String bonusDigits,
      String source,
      Instant apiConfirmedAt,
      List<Prize> prizes) {}

  /**
   * openapi {@code PensionCheckInput}.
   *
   * @param round 회차
   * @param tickets 번호
   */
  public record CheckRequest(Integer round, List<Ticket> tickets) {}

  /**
   * 즉시 확인 한 장.
   *
   * @param ticket 번호
   * @param rank 등수. 발표 전이면 {@code null}
   */
  public record CheckItem(Ticket ticket, String rank) {}

  /**
   * openapi {@code PensionCheckResult}.
   *
   * @param round 회차
   * @param state 결과 상태
   * @param items 장별 결과
   */
  public record CheckResponse(int round, String state, List<CheckItem> items) {}
}
