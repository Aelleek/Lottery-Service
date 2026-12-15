package com.lottery.lottery_service.pension.recommendation;

import static com.lottery.lottery_service.common.db.DbValues.bytes;
import static com.lottery.lottery_service.common.db.DbValues.utc;
import static com.lottery.lottery_service.common.db.DbValues.uuid;

import com.lottery.lottery_service.common.command.CommandInProgressException;
import com.lottery.lottery_service.common.command.CommandOperationStore;
import com.lottery.lottery_service.common.command.CommandResultLoader;
import com.lottery.lottery_service.common.command.CommandStart;
import com.lottery.lottery_service.common.command.CommandToken;
import com.lottery.lottery_service.common.command.CommandTokenCodec;
import com.lottery.lottery_service.common.db.RetryingTransactionTemplate;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.error.ErrorDetails;
import com.lottery.lottery_service.pension.domain.PensionNumber;
import com.lottery.lottery_service.pension.record.PensionRecordStore;
import com.lottery.lottery_service.pension.round.PensionRoundStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * 연금복권 추천 명령(12 4절). 회원만 쓴다. 판매 회차에서만, 같은 회원의 요청은 주체 행 잠금으로 차례로 처리한다. 뽑은 5장은 바로 기록으로 저장하고, 같은
 * 토큰·키·본문을 다시 보내면 저장한 그 5장을 다시 준다. 멱등 기록의 요약에는 번호 없이 기록 ID만 둔다.
 */
@Component
public class PensionRecommendationService implements CommandResultLoader {

  /** 명령 종류. */
  public static final String OPERATION = "RECOMMEND_PENSION";

  /** 완료 코드. */
  public static final String RECOMMENDED = "PENSION_RECOMMENDED";

  /** 추천 생성이 끝난 뒤 다음 생성까지의 최소 간격(로또 추천과 같다). */
  static final Duration MIN_INTERVAL = Duration.ofSeconds(1);

  private static final Set<ErrorCode> FINAL_FAILURES =
      EnumSet.of(ErrorCode.FORBIDDEN, ErrorCode.VALIDATION_FAILED, ErrorCode.ROUND_CHANGED);

  private final CommandTokenCodec tokens;
  private final CommandOperationStore operations;
  private final PensionRecordStore records;
  private final PensionRoundStore rounds;
  private final PensionTicketGenerator generator;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final ObjectMapper json = new ObjectMapper();

  /** 운영용. 생성기는 {@code SecureRandom}을 쓴다. */
  @Autowired
  public PensionRecommendationService(
      CommandTokenCodec tokens,
      CommandOperationStore operations,
      PensionRecordStore records,
      PensionRoundStore rounds,
      JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    this(
        tokens,
        operations,
        records,
        rounds,
        new PensionTicketGenerator(),
        jdbc,
        transactionManager,
        clock);
  }

  PensionRecommendationService(
      CommandTokenCodec tokens,
      CommandOperationStore operations,
      PensionRecordStore records,
      PensionRoundStore rounds,
      PensionTicketGenerator generator,
      JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    this.tokens = tokens;
    this.operations = operations;
    this.records = records;
    this.rounds = rounds;
    this.generator = generator;
    this.jdbc = jdbc;
    this.tx = new RetryingTransactionTemplate(transactionManager);
    this.clock = clock;
  }

  /**
   * 5장을 추천한다.
   *
   * @throws BusinessException 판매 회차가 아니거나 저장 순간 마감이 지났으면 {@code ROUND_CHANGED}, 일정이 없으면 {@code
   *     SCHEDULE_UNAVAILABLE}
   * @throws CommandInProgressException 같은 요청이 처리 중일 때
   */
  public Recommended recommend(
      long subjectId,
      UUID subjectPublicId,
      String commandToken,
      UUID idempotencyKey,
      int roundNo,
      PensionTicketGenerator.Mode mode) {
    CommandToken token = tokens.verify(commandToken, subjectPublicId, OPERATION);
    CommandStart start =
        operations.begin(subjectId, token, idempotencyKey, requestHash(roundNo, mode));
    if (start instanceof CommandStart.Completed completed) {
      return new Recommended(completed.publicId(), replay(subjectId, completed.publicId()));
    }
    if (start instanceof CommandStart.InProgress progress) {
      throw new CommandInProgressException(progress.publicId());
    }
    if (start instanceof CommandStart.Failed failed) {
      throw new BusinessException(ErrorCode.valueOf(failed.completionCode()), "요청을 처리하지 못했습니다.");
    }
    CommandStart.Started started = (CommandStart.Started) start;
    try {
      Data data =
          tx.execute(
              status -> {
                records.lockMember(subjectId);
                requireSelling(roundNo);
                requireInterval(subjectId);
                Set<PensionNumber> taken = records.taken(subjectId, roundNo);
                List<PensionNumber> tickets = generator.generate(mode, taken);
                List<UUID> ids = records.saveRecommended(subjectId, roundNo, tickets);
                List<Ticket> result = new ArrayList<>();
                for (int i = 0; i < tickets.size(); i++) {
                  result.add(new Ticket(ids.get(i), tickets.get(i)));
                }
                Data done = new Data(roundNo, mode.name(), result);
                jdbc.update(
                    "UPDATE actor_subject SET next_generation_at = ? WHERE id = ?",
                    utc(clock.instant().plus(MIN_INTERVAL)),
                    subjectId);
                operations.succeedWithSummary(
                    started, RECOMMENDED, write(new Summary(roundNo, mode.name(), ids)));
                return done;
              });
      return new Recommended(started.publicId(), data);
    } catch (BusinessException e) {
      if (FINAL_FAILURES.contains(e.getCode())) {
        operations.markFailed(started, e.getCode().name());
      } else {
        operations.markRetryable(started, e.getCode().name());
      }
      throw e;
    } catch (RuntimeException e) {
      operations.markRetryable(started, ErrorCode.TEMPORARILY_UNAVAILABLE.name());
      throw e;
    }
  }

  @Override
  public String operation() {
    return OPERATION;
  }

  /** 끝난 추천 명령의 5장. */
  @Override
  public Data load(
      long subjectId, UUID operationPublicId, UUID resourcePublicId, String completionCode) {
    return replay(subjectId, operationPublicId);
  }

  /**
   * 주체 행을 잠근 뒤 다른 추천 생성 중이거나 직전 생성에서 최소 간격이 지나지 않았는지 본다(03 6.5절 "추천 생성"). 로또 추천과 같은 주체 컬럼을 쓴다.
   *
   * @throws BusinessException 생성 중이거나 간격 전이면 {@code GENERATION_BUSY}(다시 시도할 시각 포함)
   */
  private void requireInterval(long subjectId) {
    Map<String, Object> row =
        jdbc.queryForMap(
            "SELECT generation_lease_until, next_generation_at FROM actor_subject WHERE id = ?",
            subjectId);
    Instant now = clock.instant();
    Instant retryAt = null;
    for (String column : List.of("generation_lease_until", "next_generation_at")) {
      LocalDateTime value = (LocalDateTime) row.get(column);
      Instant at = value == null ? null : value.toInstant(ZoneOffset.UTC);
      if (at != null && at.isAfter(now) && (retryAt == null || at.isAfter(retryAt))) {
        retryAt = at;
      }
    }
    if (retryAt != null) {
      throw new BusinessException(
          ErrorCode.GENERATION_BUSY, "잠시 뒤 다시 시도해 주세요.", ErrorDetails.retryAt(retryAt));
    }
  }

  /** 주체 행을 잠근 뒤 판매 회차인지 본다. 마감이 지났으면 저장하지 않는다. */
  private void requireSelling(int roundNo) {
    PensionRoundStore.Context context =
        rounds
            .context(clock.instant())
            .orElseThrow(
                () -> new BusinessException(ErrorCode.SCHEDULE_UNAVAILABLE, "회차 일정을 확인할 수 없습니다."));
    if (!context.recommendationOpen() || context.currentRound() != roundNo) {
      throw new BusinessException(ErrorCode.ROUND_CHANGED, "회차 정보를 새로 확인해 주세요.");
    }
  }

  private Data replay(long subjectId, UUID operationPublicId) {
    Summary summary;
    try {
      summary =
          json.readValue(
              operations
                  .summary(operationPublicId)
                  .orElseThrow(
                      () -> new BusinessException(ErrorCode.RESPONSE_EXPIRED, "처음 결과를 찾을 수 없습니다.")),
              Summary.class);
    } catch (JacksonException e) {
      throw new IllegalStateException("pension recommendation summary is invalid", e);
    }
    List<Ticket> tickets = new ArrayList<>();
    for (UUID id : summary.recordIds()) {
      List<Map<String, Object>> rows =
          jdbc.queryForList(
              "SELECT public_id, group_no, digits FROM pension_record WHERE public_id = ?"
                  + " AND owner_subject_id = ?",
              bytes(id),
              subjectId);
      if (rows.isEmpty()) {
        throw new BusinessException(ErrorCode.RESPONSE_EXPIRED, "처음 결과를 찾을 수 없습니다.");
      }
      Map<String, Object> row = rows.get(0);
      tickets.add(
          new Ticket(
              uuid((byte[]) row.get("public_id")),
              PensionNumber.of(
                  ((Number) row.get("group_no")).intValue(), (String) row.get("digits"))));
    }
    return new Data(summary.round(), summary.mode(), tickets);
  }

  private String write(Summary summary) {
    try {
      return json.writeValueAsString(summary);
    } catch (JacksonException e) {
      throw new IllegalStateException(e);
    }
  }

  static byte[] requestHash(int roundNo, PensionTicketGenerator.Mode mode) {
    try {
      return MessageDigest.getInstance("SHA-256")
          .digest(("pension-recommend|" + roundNo + "|" + mode).getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * 처리 결과.
   *
   * @param operationId 명령 외부 ID
   * @param data 5장
   */
  public record Recommended(UUID operationId, Data data) {}

  /**
   * 추천 한 장.
   *
   * @param recordId 저장한 기록 외부 ID
   * @param ticket 번호
   */
  public record Ticket(UUID recordId, PensionNumber ticket) {}

  /**
   * 추천 결과.
   *
   * @param round 회차
   * @param mode 방식
   * @param tickets 5장
   */
  public record Data(int round, String mode, List<Ticket> tickets) {}

  /**
   * 멱등 기록에 남기는 번호 없는 요약.
   *
   * @param round 회차
   * @param mode 방식
   * @param recordIds 저장한 기록 외부 ID(장 순서)
   */
  public record Summary(int round, String mode, List<UUID> recordIds) {}
}
