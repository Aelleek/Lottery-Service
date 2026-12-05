package com.lottery.lottery_service.pension.record;

import com.lottery.lottery_service.common.command.CommandOperationStore;
import com.lottery.lottery_service.common.command.CommandResultLoader;
import com.lottery.lottery_service.common.command.CommandStart;
import com.lottery.lottery_service.common.command.CommandToken;
import com.lottery.lottery_service.common.command.CommandTokenCodec;
import com.lottery.lottery_service.common.db.RetryingTransactionTemplate;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.pension.domain.PensionNumber;
import com.lottery.lottery_service.recommendation.CommandInProgressException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * 연금복권 구매 등록 명령을 멱등하게 처리한다(12 5절, 06 1.1절). 처음 처리할 때 항목별 결과를 번호 없는 요약으로 멱등 기록에 남기고, 같은 토큰·키·본문이 다시
 * 오면 그 요약으로 처음 결과를 돌려준다. 로또 구매 등록과 같은 방식이다.
 */
@Component
public class PensionPurchaseCommandService implements CommandResultLoader {

  /** 명령 종류. 명령 토큰에 묶인다. */
  public static final String OPERATION = "REGISTER_PENSION_PURCHASE";

  /** 완료 코드. */
  public static final String REGISTERED = "PENSION_PURCHASE_REGISTERED";

  /** 화면이 붙이는 항목 ID의 최대 길이. */
  public static final int MAX_CLIENT_ITEM_ID = 64;

  private static final Set<ErrorCode> FINAL_FAILURES =
      EnumSet.of(
          ErrorCode.FORBIDDEN,
          ErrorCode.NOT_FOUND,
          ErrorCode.VALIDATION_FAILED,
          ErrorCode.ROUND_NOT_OPEN);

  private final CommandTokenCodec tokens;
  private final CommandOperationStore operations;
  private final PensionRecordStore records;
  private final TransactionTemplate tx;
  private final ObjectMapper json = new ObjectMapper();

  /** 서비스를 만든다. */
  public PensionPurchaseCommandService(
      CommandTokenCodec tokens,
      CommandOperationStore operations,
      PensionRecordStore records,
      PlatformTransactionManager transactionManager) {
    this.tokens = tokens;
    this.operations = operations;
    this.records = records;
    this.tx = new RetryingTransactionTemplate(transactionManager);
  }

  /**
   * 구매 등록 명령을 처리한다.
   *
   * @throws BusinessException 입력이 틀리면 {@code VALIDATION_FAILED}, 판매 시작 전 회차면 {@code ROUND_NOT_OPEN}
   * @throws CommandInProgressException 같은 요청이 처리 중일 때
   */
  public Registered register(
      long subjectId,
      UUID subjectPublicId,
      String commandToken,
      UUID idempotencyKey,
      int roundNo,
      List<Entry> entries) {
    validate(roundNo, entries);
    CommandToken token = tokens.verify(commandToken, subjectPublicId, OPERATION);
    CommandStart start =
        operations.begin(subjectId, token, idempotencyKey, requestHash(roundNo, entries));
    if (start instanceof CommandStart.Completed completed) {
      return new Registered(completed.publicId(), replay(completed.publicId()));
    }
    if (start instanceof CommandStart.InProgress progress) {
      throw new CommandInProgressException(progress.publicId());
    }
    if (start instanceof CommandStart.Failed failed) {
      throw new BusinessException(ErrorCode.valueOf(failed.completionCode()), "요청을 처리하지 못했습니다.");
    }
    CommandStart.Started started = (CommandStart.Started) start;
    try {
      PurchaseData data =
          tx.execute(
              status -> {
                List<PensionNumber> tickets = entries.stream().map(Entry::ticket).toList();
                Map<PensionNumber, PensionRecordStore.Item> byTicket = new HashMap<>();
                for (PensionRecordStore.Item item : records.register(subjectId, roundNo, tickets)) {
                  byTicket.put(item.ticket(), item);
                }
                List<ItemResult> items = new ArrayList<>();
                for (Entry entry : entries) {
                  PensionRecordStore.Item item = byTicket.get(entry.ticket());
                  items.add(
                      new ItemResult(
                          entry.clientItemId(),
                          item.recordId(),
                          Long.toString(item.version()),
                          item.outcome().name()));
                }
                PurchaseData result = new PurchaseData(roundNo, items);
                operations.succeedWithSummary(started, REGISTERED, write(result));
                return result;
              });
      return new Registered(started.publicId(), data);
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

  /** 끝난 명령의 처음 결과. */
  @Override
  public PurchaseData load(
      long subjectId, UUID operationPublicId, UUID resourcePublicId, String completionCode) {
    return replay(operationPublicId);
  }

  private PurchaseData replay(UUID operationPublicId) {
    String summary =
        operations
            .summary(operationPublicId)
            .orElseThrow(
                () -> new BusinessException(ErrorCode.RESPONSE_EXPIRED, "처음 결과를 찾을 수 없습니다."));
    try {
      return json.readValue(summary, PurchaseData.class);
    } catch (JacksonException e) {
      throw new IllegalStateException("pension purchase summary is invalid", e);
    }
  }

  private String write(PurchaseData data) {
    try {
      return json.writeValueAsString(data);
    } catch (JacksonException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void validate(int roundNo, List<Entry> entries) {
    if (roundNo < 1) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "회차를 확인해 주세요.");
    }
    if (entries == null || entries.isEmpty() || entries.size() > PensionRecordStore.MAX_TICKETS) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "한 번에 1~50장까지 등록할 수 있습니다.");
    }
    Set<String> ids = new HashSet<>();
    for (Entry entry : entries) {
      String id = entry.clientItemId();
      if (id == null
          || id.isEmpty()
          || id.length() > MAX_CLIENT_ITEM_ID
          || entry.ticket() == null
          || !ids.add(id)) {
        throw new BusinessException(ErrorCode.VALIDATION_FAILED, "입력 항목을 확인해 주세요.");
      }
    }
  }

  static byte[] requestHash(int roundNo, List<Entry> entries) {
    StringBuilder text = new StringBuilder("pension|").append(roundNo);
    for (Entry entry : entries) {
      text.append('|')
          .append(entry.clientItemId())
          .append('=')
          .append(entry.ticket().group())
          .append(':')
          .append(entry.ticket().digits());
    }
    try {
      return MessageDigest.getInstance("SHA-256")
          .digest(text.toString().getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * 처리 결과.
   *
   * @param operationId 명령 외부 ID
   * @param data 처음 결과
   */
  public record Registered(UUID operationId, PurchaseData data) {}

  /**
   * 입력 항목.
   *
   * @param clientItemId 화면이 붙인 항목 ID
   * @param ticket 번호
   */
  public record Entry(String clientItemId, PensionNumber ticket) {}

  /**
   * 항목별 결과. 번호는 담지 않는다.
   *
   * @param clientItemId 입력 항목 ID
   * @param recordId 기록 외부 ID
   * @param version 기록 버전(십진 문자열)
   * @param outcome 결과(CREATED·CONVERTED·ALREADY_REGISTERED)
   */
  public record ItemResult(String clientItemId, UUID recordId, String version, String outcome) {}

  /**
   * 구매 등록 결과.
   *
   * @param round 회차
   * @param items 입력 순서의 항목별 결과
   */
  public record PurchaseData(int round, List<ItemResult> items) {}
}
