package com.lottery.lottery_service.pension.web;

import static com.lottery.lottery_service.common.db.DbValues.instant;
import static com.lottery.lottery_service.common.db.DbValues.uuid;

import com.lottery.lottery_service.admin.AdminAccess;
import com.lottery.lottery_service.admin.AdminCommandRunner;
import com.lottery.lottery_service.admin.AdminOperations;
import com.lottery.lottery_service.admin.AdminRole;
import com.lottery.lottery_service.auth.MemberPrincipal;
import com.lottery.lottery_service.auth.Reauthentication;
import com.lottery.lottery_service.common.db.DbValues;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.number.DecimalVersion;
import com.lottery.lottery_service.common.web.CanonicalUuid;
import com.lottery.lottery_service.pension.domain.InvalidPensionNumberException;
import com.lottery.lottery_service.pension.domain.PensionWinning;
import com.lottery.lottery_service.pension.result.PensionResultPublisher;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 연금복권 관리자 API(12 6.2·9절). 관리자 세션은 앞의 확인기가 본다. 결과 목록은 OPERATOR 이상, 격리 승인과 직접 등록은 ADMIN이고 사유와 감사가
 * 남는다. 같은 키 재전송은 {@link AdminCommandRunner}가 맡는다. 직접 등록은 최근 5분 재인증이 필요하다.
 */
@RestController
@ConditionalOnProperty(prefix = "lottery.api-v1", name = "enabled", havingValue = "true")
public class PensionAdminController {

  private final AdminAccess access;
  private final AdminOperations operations;
  private final AdminCommandRunner commands;
  private final PensionResultPublisher publisher;
  private final PensionResultController results;
  private final JdbcTemplate jdbc;
  private final Clock clock;

  /** 컨트롤러를 만든다. */
  public PensionAdminController(
      AdminAccess access,
      AdminOperations operations,
      AdminCommandRunner commands,
      PensionResultPublisher publisher,
      PensionResultController results,
      JdbcTemplate jdbc,
      Clock clock) {
    this.access = access;
    this.operations = operations;
    this.commands = commands;
    this.publisher = publisher;
    this.results = results;
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** 회차의 게시본과 격리 행(OPERATOR 이상). 회차 행이 없으면 404. */
  @GetMapping("/api/v1/admin/pension/rounds/{round}/results")
  public ResponseEntity<Results> list(Authentication auth, @PathVariable("round") int round) {
    MemberPrincipal member = member(auth);
    access.require(member.memberId(), AdminRole.OPERATOR);
    List<Long> versions =
        jdbc.queryForList(
            "SELECT publication_version FROM pension_round WHERE round_no = ?", Long.class, round);
    if (versions.isEmpty()) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "회차를 찾을 수 없습니다.");
    }
    List<Item> items =
        jdbc
            .queryForList(
                "SELECT public_id, revision, state, source, first_group, first_digits, bonus_digits,"
                    + " fetched_at, published_at, api_confirmed_at FROM pension_result"
                    + " WHERE round_no = ? ORDER BY revision",
                round)
            .stream()
            .map(PensionAdminController::item)
            .toList();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new Results(round, Long.toString(versions.get(0)), items));
  }

  /** 격리된 결과를 새 게시본으로 승인한다(ADMIN). 응답은 그 회차의 지금 결과다. */
  @PostMapping("/api/v1/admin/pension/results/{resultId}/publication")
  public ResponseEntity<PensionResultController.ResultResponse> publish(
      Authentication auth,
      @PathVariable("resultId") String resultId,
      @RequestHeader("Idempotency-Key") String idempotencyKey,
      @RequestBody PublicationInput input) {
    MemberPrincipal member = member(auth);
    UUID publicId = parseId(resultId, ErrorCode.NOT_FOUND);
    if (input == null) {
      throw invalid();
    }
    long expected = version(input.expectedPublicationVersion());
    String reason = reason(input.reason());
    String summary =
        commands.run(
            member.subjectId(),
            "ADMIN_PENSION_RESULT_PUBLISH",
            parseId(idempotencyKey, ErrorCode.VALIDATION_FAILED),
            publicId + "|" + expected + "|" + reason,
            true,
            operationId -> {
              List<Map<String, Object>> rows =
                  jdbc.queryForList(
                      "SELECT id, round_no FROM pension_result WHERE public_id = ?",
                      (Object) DbValues.bytes(publicId));
              if (rows.isEmpty()) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "요청한 내용을 찾을 수 없습니다.");
              }
              long id = ((Number) rows.get(0).get("id")).longValue();
              operations.audited(
                  member.memberId(),
                  AdminRole.ADMIN,
                  "PENSION_RESULT_PUBLISH",
                  "PENSION_RESULT",
                  Long.toString(id),
                  reason,
                  "{\"publicationVersion\":" + expected + "}",
                  () -> {
                    publisher.approve(id, expected);
                    return "{\"publicationVersion\":" + (expected + 1) + "}";
                  });
              return Integer.toString(((Number) rows.get(0).get("round_no")).intValue());
            });
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(results.result(Integer.parseInt(summary)));
  }

  /** 결과 직접 등록(ADMIN). 최근 5분 안 재인증이 필요하다. 201과 그 회차의 지금 결과를 준다. */
  @PostMapping("/api/v1/admin/pension/rounds/{round}/results")
  public ResponseEntity<PensionResultController.ResultResponse> register(
      Authentication auth,
      HttpServletRequest request,
      @PathVariable("round") int round,
      @RequestHeader("Idempotency-Key") String idempotencyKey,
      @RequestBody ManualInput input) {
    MemberPrincipal member = member(auth);
    if (round < 1 || input == null || input.first() == null) {
      throw invalid();
    }
    PensionWinning winning;
    try {
      winning =
          PensionWinning.of(
              input.first().group() == null ? 0 : input.first().group(),
              input.first().digits(),
              input.bonusDigits());
    } catch (InvalidPensionNumberException e) {
      throw invalid();
    }
    long expected = version(input.expectedPublicationVersion());
    String reason = reason(input.reason());
    Instant reauthenticatedAt = Reauthentication.lastAt(request).orElse(null);
    commands.run(
        member.subjectId(),
        "ADMIN_PENSION_RESULT_REGISTER",
        parseId(idempotencyKey, ErrorCode.VALIDATION_FAILED),
        round + "|" + winning + "|" + winning.bonusDigits() + "|" + expected + "|" + reason,
        true,
        operationId -> {
          operations.audited(
              member.memberId(),
              AdminRole.ADMIN,
              "PENSION_RESULT_MANUAL_REGISTER",
              "PENSION_ROUND",
              Integer.toString(round),
              reason,
              "{\"publicationVersion\":" + expected + "}",
              () -> {
                Instant now = clock.instant();
                if (reauthenticatedAt == null
                    || reauthenticatedAt.isAfter(now)
                    || now.isAfter(reauthenticatedAt.plus(AdminOperations.REAUTH_WINDOW))) {
                  throw new BusinessException(ErrorCode.REAUTH_REQUIRED, "다시 인증해 주세요.");
                }
                long id = publisher.registerManual(round, winning, member.memberId(), expected);
                return "{\"resultId\":" + id + "}";
              });
          return Integer.toString(round);
        });
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(results.result(round));
  }

  private static Item item(Map<String, Object> row) {
    return new Item(
        uuid((byte[]) row.get("public_id")),
        ((Number) row.get("revision")).intValue(),
        (String) row.get("state"),
        (String) row.get("source"),
        new PensionResultController.Ticket(
            ((Number) row.get("first_group")).intValue(), (String) row.get("first_digits")),
        (String) row.get("bonus_digits"),
        instant((LocalDateTime) row.get("fetched_at")),
        row.get("published_at") == null ? null : instant((LocalDateTime) row.get("published_at")),
        row.get("api_confirmed_at") == null
            ? null
            : instant((LocalDateTime) row.get("api_confirmed_at")));
  }

  private static MemberPrincipal member(Authentication auth) {
    if (auth == null || !(auth.getPrincipal() instanceof MemberPrincipal member)) {
      throw new BusinessException(ErrorCode.UNAUTHENTICATED, "로그인이 필요합니다.");
    }
    return member;
  }

  private static String reason(String reason) {
    if (reason == null || reason.isBlank() || reason.length() > 500) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "사유를 1~500자로 적어 주세요.");
    }
    return reason;
  }

  private static long version(String value) {
    try {
      return DecimalVersion.parse(value);
    } catch (NumberFormatException | NullPointerException e) {
      throw invalid();
    }
  }

  private static UUID parseId(String value, ErrorCode onError) {
    try {
      return CanonicalUuid.parse(value);
    } catch (IllegalArgumentException | NullPointerException e) {
      throw new BusinessException(
          onError, onError == ErrorCode.NOT_FOUND ? "요청한 내용을 찾을 수 없습니다." : "입력 형식을 확인해 주세요.");
    }
  }

  private static BusinessException invalid() {
    return new BusinessException(ErrorCode.VALIDATION_FAILED, "입력을 확인해 주세요.");
  }

  /**
   * 요청 본문(openapi {@code PublicationInput}).
   *
   * @param expectedPublicationVersion 화면이 본 게시 버전(십진 문자열)
   * @param reason 사유(1~500자)
   */
  public record PublicationInput(String expectedPublicationVersion, String reason) {}

  /**
   * 요청 본문(openapi {@code PensionManualResultInput}).
   *
   * @param first 1등 번호
   * @param bonusDigits 보너스 6자리
   * @param expectedPublicationVersion 화면이 본 게시 버전
   * @param reason 사유
   */
  public record ManualInput(
      PensionResultController.Ticket first,
      String bonusDigits,
      String expectedPublicationVersion,
      String reason) {

    @Override
    public String toString() {
      return "ManualInput[redacted]";
    }
  }

  /**
   * 결과 행(openapi {@code PensionAdminResults.results}).
   *
   * @param resultId 결과 외부 ID
   * @param revision 회차 안 순번
   * @param state 상태
   * @param source 출처
   * @param first 1등 번호
   * @param bonusDigits 보너스 6자리
   * @param fetchedAt 수집 시각
   * @param publishedAt 게시 시각
   * @param apiConfirmedAt 원천 확인 시각
   */
  public record Item(
      UUID resultId,
      int revision,
      String state,
      String source,
      PensionResultController.Ticket first,
      String bonusDigits,
      Instant fetchedAt,
      Instant publishedAt,
      Instant apiConfirmedAt) {}

  /**
   * openapi {@code PensionAdminResults}.
   *
   * @param round 회차
   * @param publicationVersion 현재 게시 버전(십진 문자열)
   * @param results 결과 행
   */
  public record Results(int round, String publicationVersion, List<Item> results) {}
}
