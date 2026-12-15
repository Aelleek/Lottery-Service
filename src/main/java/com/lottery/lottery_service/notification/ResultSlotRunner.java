package com.lottery.lottery_service.notification;

import static com.lottery.lottery_service.common.db.DbValues.utc;

import com.lottery.lottery_service.common.db.RetryingTransactionTemplate;
import com.lottery.lottery_service.common.error.ExceptionLogs;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.result.query.ResultState;
import com.lottery.lottery_service.result.query.RoundResultQuery;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 결과 알림 슬롯 하나를 실행한다(05 8.2절). 메시지마다 짧은 트랜잭션으로 직전 확인과 IN_FLIGHT 예약을 커밋한 뒤 트랜잭션 밖에서 제공자를 부르고, 결과를 다시
 * 짧은 트랜잭션으로 남긴다. 한 회원의 오류가 다른 회원의 발송을 막지 않는다. 결과 수집은 이 단위 밖에서 미리 시도한다.
 */
@Slf4j
@Component
public class ResultSlotRunner {

  /** 결과 알림 1건의 비용(0.1원 단위). 13원+VAT. */
  static final long COST_UNITS = 143;

  private final JdbcTemplate jdbc;
  private final ResultMessageStore messages;
  private final MessageSender sender;
  private final JobStore jobs;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final RoundResultQuery results;
  private final DeliveryPause pause;

  /** 실행기를 만든다. */
  public ResultSlotRunner(
      JdbcTemplate jdbc,
      ResultMessageStore messages,
      MessageSender sender,
      JobStore jobs,
      PlatformTransactionManager transactionManager,
      Clock clock,
      DeliveryPause pause) {
    this.jdbc = jdbc;
    this.messages = messages;
    this.sender = sender;
    this.jobs = jobs;
    this.tx = new RetryingTransactionTemplate(transactionManager);
    this.clock = clock;
    this.results = new RoundResultQuery(jdbc);
    this.pause = pause;
  }

  /** 사고 대응으로 외부 발송을 멈췄는지(07 7절 2번). */
  public boolean deliveryPaused() {
    return pause.paused();
  }

  /** 슬롯을 실행하고 결과를 돌려준다. 운영자 알림 대상 슬롯이 실패하면 운영자 알림 job을 등록하고, 마지막 슬롯이 실패하면 남은 메시지를 멈춘다. */
  public SlotResult run(int roundNo, ResultSlot slot) {
    return run(roundNo, slot, () -> {});
  }

  /**
   * {@link #run(int, ResultSlot)}와 같고, 메시지마다 보내기 전에 {@code beforeEach}를 부른다. 발송 슬롯 job은 여기서 lease를
   * 늘리고, lease를 잃었으면 예외로 발송을 멈춘다.
   */
  public SlotResult run(int roundNo, ResultSlot slot, Runnable beforeEach) {
    SlotResult result = execute(roundNo, slot.at(), beforeEach);
    if (!result.success()) {
      tx.executeWithoutResult(
          status -> {
            if (slot.alertOnFailure()) {
              jobs.enqueue(
                  JobStore.OPERATOR_ALERT,
                  "slot-failed:" + roundNo + ":" + slot.at(),
                  "{\"kind\":\"SLOT_FAILED\",\"roundNo\":"
                      + roundNo
                      + ",\"slotAt\":\""
                      + slot.at()
                      + "\",\"targets\":"
                      + targets(roundNo, result.cause())
                      + ",\"cause\":\""
                      + result.cause()
                      + "\",\"failed\":"
                      + result.failed()
                      + ",\"unknown\":"
                      + result.unknown()
                      + ",\"budgetBlocked\":"
                      + result.budgetBlocked()
                      + ",\"providerFailed\":"
                      + result.providerFailed()
                      + ",\"last\":"
                      + slot.last()
                      + "}",
                  clock.instant());
            }
            if (slot.last()) {
              messages.haltRemaining(roundNo);
            }
          });
    }
    return result;
  }

  private SlotResult execute(int roundNo, Instant slotAt, Runnable beforeEach) {
    Long published =
        jdbc.queryForObject(
            "SELECT published_result_id FROM lotto_round WHERE round_no = ?", Long.class, roundNo);
    if (published == null) {
      boolean fetchFailing =
          results.find(roundNo).map(r -> r.state() == ResultState.DELAYED).orElse(false);
      return new SlotResult(
          false, fetchFailing ? "RESULT_FETCH_ERROR" : "RESULT_NOT_PUBLISHED", 0, 0, 0);
    }
    if (evaluationPending(roundNo)) {
      return new SlotResult(false, "EVALUATION_PENDING", 0, 0, 0);
    }
    tx.execute(status -> messages.createMissing(roundNo));
    if (pause.paused()) {
      int waiting = messages.sendable(roundNo).size();
      if (waiting > 0) {
        return new SlotResult(false, "DELIVERY_PAUSED", waiting, unknownCount(roundNo), 0);
      }
    }
    int failed = 0;
    int sent = 0;
    int budgetBlocked = 0;
    int providerFailed = 0;
    boolean publicationChanged = false;
    for (long id : messages.sendable(roundNo)) {
      beforeEach.run();
      Boolean ready;
      try {
        ready =
            tx.execute(
                status -> {
                  if (!messages.publicationIs(roundNo, published)) {
                    return null;
                  }
                  return messages.recheck(id) && messages.startSending(id, COST_UNITS);
                });
      } catch (RuntimeException e) {
        log.warn(
            "result message prepare failed message={} cause={}", id, e.getClass().getSimpleName());
        failed++;
        continue;
      }
      if (ready == null) {
        publicationChanged = true;
        break;
      }
      if (!Boolean.TRUE.equals(ready)) {
        if (stateOf(id).equals("PENDING") || stateOf(id).equals("RETRY_WAIT")) {
          budgetBlocked++;
          failed++;
        }
        continue;
      }
      SendOutcome outcome;
      try {
        outcome = sender.send(id);
      } catch (RuntimeException e) {
        outcome = new SendOutcome.Unknown();
      }
      SendOutcome recorded = outcome;
      try {
        tx.executeWithoutResult(status -> messages.recordOutcome(id, recorded));
      } catch (RuntimeException e) {
        ExceptionLogs.warn(log, "result message outcome not saved message={}", e, id);
        failed++;
        continue;
      }
      if (outcome instanceof SendOutcome.Accepted) {
        sent++;
      } else {
        if (outcome instanceof SendOutcome.NotAccepted || outcome instanceof SendOutcome.Rejected) {
          providerFailed++;
        }
        failed++;
      }
    }
    int unknown = unknownCount(roundNo);
    if (publicationChanged) {
      return new SlotResult(false, "EVALUATION_PENDING", failed, unknown, sent);
    }
    failed = Math.max(failed, failedSince(roundNo, slotAt));
    if (failed == 0) {
      return new SlotResult(true, null, 0, unknown, sent);
    }
    return new SlotResult(
        false,
        cause(budgetBlocked, providerFailed, sent),
        failed,
        unknown,
        sent,
        budgetBlocked,
        providerFailed);
  }

  /**
   * 이 슬롯 시각 뒤에 시도했는데 받지 못한 메시지 수. 같은 슬롯 job이 일부 실패 뒤 서버가 죽어 다시 돌면, 이미 실패한 메시지는 다시 보낼 대상이 아니라 이번 실행의
   * 셈에 들어가지 않는다. 그래도 슬롯 실패와 알림이 빠지지 않게 메시지 상태로 다시 센다.
   */
  private int failedSince(int roundNo, Instant slotAt) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM delivery_message WHERE round_no = ? AND purpose = 'RESULT'"
            + " AND state IN ('FAILED','UNKNOWN','RETRY_WAIT') AND last_attempt_at >= ?",
        Integer.class,
        roundNo,
        utc(slotAt));
  }

  private int unknownCount(int roundNo) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM delivery_message WHERE round_no = ? AND purpose = 'RESULT'"
            + " AND state = 'UNKNOWN'",
        Integer.class,
        roundNo);
  }

  private static String cause(int budgetBlocked, int providerFailed, int sent) {
    if (budgetBlocked > 0) {
      return "BUDGET_EXHAUSTED";
    }
    return providerFailed > 0 && sent == 0 ? "PROVIDER_ERROR" : "PARTIAL_FAILURE";
  }

  /** 마감 전 회원 기록 중 지금 게시본으로 아직 판정하지 않은 것이 있으면 {@code true}. */
  boolean evaluationPending(int roundNo) {
    List<Integer> pending =
        jdbc.queryForList(
            "SELECT 1 FROM lotto_record l JOIN lotto_round r ON r.round_no = l.round_no"
                + " JOIN actor_subject s ON s.id = l.owner_subject_id AND s.kind = 'MEMBER'"
                + " WHERE l.round_no = ? AND l.deleted_at IS NULL AND l.created_at < r.cutoff_close_at"
                + " AND NOT EXISTS (SELECT 1 FROM winning_evaluation e WHERE e.record_id = l.id"
                + " AND e.result_id = r.published_result_id AND e.record_version = l.version) LIMIT 1",
            Integer.class,
            roundNo);
    return !pending.isEmpty();
  }

  private String targets(int roundNo, String cause) {
    if ("RESULT_NOT_PUBLISHED".equals(cause)
        || "RESULT_FETCH_ERROR".equals(cause)
        || "EVALUATION_PENDING".equals(cause)) {
      return "null";
    }
    return String.valueOf(
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM delivery_message WHERE round_no = ? AND purpose = 'RESULT'"
                + " AND state <> 'SUPPRESSED'",
            Long.class,
            roundNo));
  }

  private String stateOf(long id) {
    return jdbc.queryForObject("SELECT state FROM delivery_message WHERE id = ?", String.class, id);
  }
}
