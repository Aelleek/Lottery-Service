package com.lottery.lottery_service.notification;

import static com.lottery.lottery_service.common.db.DbValues.instant;

import com.lottery.lottery_service.admin.AdminRole;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.job.JobStore;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 수동 다시 보내기(05 8.6절, D-031). 결과 게시 후 7일 안에서만 할 수 있다. HALTED·RETRY_WAIT 메시지를 PENDING으로 되돌리고 슬롯 실행과
 * 같은 절차를 한 번 돈다. 접수됐거나(ACCEPTED·DELIVERED) 접수 확인 중(UNKNOWN)인 메시지와 SUPPRESSED는 건드리지 않는다. 권한·다중 요소
 * 인증·사유 감사는 호출한 쪽에서 한다. 끝나면 회차, 실행한 역할, 접수·실패·확인 중 건수로 운영자 알림을 등록한다(07 2.1절).
 */
@Component
public class ManualResendService {

  /** 운영자 알림 종류. */
  public static final String ALERT_KIND = "MANUAL_RESEND";

  private final JdbcTemplate jdbc;
  private final ResultSlotRunner runner;
  private final JobStore jobs;
  private final TransactionTemplate tx;
  private final Clock clock;

  /** 서비스를 만든다. */
  public ManualResendService(
      JdbcTemplate jdbc,
      ResultSlotRunner runner,
      JobStore jobs,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    this.jdbc = jdbc;
    this.runner = runner;
    this.jobs = jobs;
    this.tx = new TransactionTemplate(transactionManager);
    this.clock = clock;
  }

  /**
   * 다시 보낸다.
   *
   * @param actor 실행한 관리자의 역할
   * @throws BusinessException 결과가 게시되지 않았거나, 기한이 지났거나, 알림 계획을 이미 닫았으면(05 8.7절) {@code
   *     DISPATCH_WINDOW_CLOSED}, 사고 대응으로 발송을 멈췄으면 {@code TEMPORARILY_UNAVAILABLE}
   */
  public SlotResult resend(int roundNo, AdminRole actor) {
    return resend(roundNo, actor, () -> {});
  }

  /**
   * {@link #resend(int, AdminRole)}와 같고, 메시지마다 보내기 전에 {@code beforeEach}를 부른다(명령 처리 권한 연장). 재판정 중이면
   * 아무것도 바꾸지 않고 {@code EVALUATION_PENDING}을 돌려준다. 되돌린 직후 정정이 게시되면 슬롯 절차가 판정 대기로 끝나 대기(PENDING)가 남지만
   * 보내지는 않고, 다음 다시 보내기나 계획 완료가 처리한다.
   */
  public SlotResult resend(int roundNo, AdminRole actor, Runnable beforeEach) {
    if (runner.deliveryPaused()) {
      throw new BusinessException(ErrorCode.TEMPORARILY_UNAVAILABLE, "발송을 멈춘 동안에는 다시 보낼 수 없습니다.");
    }
    Instant now = clock.instant();
    Boolean pending =
        tx.execute(
            status -> {
              List<LocalDateTime> published =
                  jdbc.queryForList(
                      "SELECT d.published_at FROM lotto_round r"
                          + " JOIN draw_result d ON d.id = r.published_result_id"
                          + " WHERE r.round_no = ? AND r.notification_plan_closed_at IS NULL"
                          + " FOR SHARE OF r",
                      LocalDateTime.class,
                      roundNo);
              if (published.isEmpty()
                  || !now.isBefore(instant(published.get(0)).plus(ResultMessageStore.VALIDITY))) {
                throw new BusinessException(ErrorCode.DISPATCH_WINDOW_CLOSED, "다시 보내기 기한이 지났습니다.");
              }
              if (runner.evaluationPending(roundNo)) {
                return true;
              }
              jdbc.update(
                  "UPDATE delivery_message SET state = 'PENDING', version = version + 1"
                      + " WHERE round_no = ? AND purpose = 'RESULT'"
                      + " AND state IN ('HALTED','RETRY_WAIT')",
                  roundNo);
              return false;
            });
    SlotResult result =
        Boolean.TRUE.equals(pending)
            ? new SlotResult(false, "EVALUATION_PENDING", 0, 0, 0)
            : runner.run(roundNo, new ResultSlot(now, false, false), beforeEach);
    jobs.enqueue(
        JobStore.OPERATOR_ALERT,
        "manual-resend:" + roundNo + ":" + now,
        "{\"kind\":\""
            + ALERT_KIND
            + "\",\"roundNo\":"
            + roundNo
            + ",\"actor\":\""
            + actor
            + "\",\"sent\":"
            + result.sent()
            + ",\"failed\":"
            + result.failed()
            + ",\"unknown\":"
            + result.unknown()
            + "}",
        now);
    return result;
  }
}
