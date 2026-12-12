package com.lottery.lottery_service.pension.result;

import static com.lottery.lottery_service.common.db.DbValues.bytes;
import static com.lottery.lottery_service.common.db.DbValues.instant;
import static com.lottery.lottery_service.common.db.DbValues.utc;

import com.lottery.lottery_service.common.db.RetryingTransactionTemplate;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.error.ErrorDetails;
import com.lottery.lottery_service.common.job.JobStore;
import com.lottery.lottery_service.common.time.SeoulTime;
import com.lottery.lottery_service.config.ReleaseMode;
import com.lottery.lottery_service.notification.personal.PersonalNotificationJobHandler;
import com.lottery.lottery_service.pension.domain.PensionNumber;
import com.lottery.lottery_service.pension.domain.PensionWinning;
import com.lottery.lottery_service.pension.source.PensionDraw;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 연금복권 결과를 게시하고 격리하고 승인한다(12 6.1·6.2절). 게시본이 없는 회차는 바로 게시하고, 게시본과 다르면 격리 행을 만들고 운영자에게 알린다. 판정은 저장하지
 * 않으므로 게시할 때 판정 job이 없다(12 6.3). {@code personal}이면 게시하는 트랜잭션에 개인 당첨 알림 job을 등록한다.
 */
@Component
public class PensionResultPublisher {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final JobStore jobs;
  private final Clock clock;
  private final boolean personal;

  /** 게시기를 만든다. */
  public PensionResultPublisher(
      JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager,
      JobStore jobs,
      Clock clock,
      ReleaseMode mode) {
    this.jdbc = jdbc;
    this.tx = new RetryingTransactionTemplate(transactionManager);
    this.jobs = jobs;
    this.clock = clock;
    this.personal = mode.personal();
  }

  /** 결과 원천에서 받은 한 회차를 처리한다. */
  public Outcome receive(PensionDraw draw) {
    return tx.execute(status -> receiveLocked(draw));
  }

  private Outcome receiveLocked(PensionDraw draw) {
    Map<String, Object> round = findRound(draw.round());
    if (round == null) {
      return Outcome.ROUND_MISSING;
    }
    LocalDate drawDate = SeoulTime.dateOf(instant((LocalDateTime) round.get("draw_at")));
    if (!drawDate.equals(draw.drawDate())) {
      return Outcome.DATE_MISMATCH;
    }
    Object publishedId = round.get("published_result_id");
    if (publishedId == null) {
      long id = insert(draw.round(), draw.winning(), draw.drawDate(), "VERIFIED", "API", null);
      publish(draw.round(), id);
      return Outcome.PUBLISHED;
    }
    long published = ((Number) publishedId).longValue();
    Map<String, Object> current =
        jdbc.queryForMap(
            "SELECT first_group, first_digits, bonus_digits, source, api_confirmed_at"
                + " FROM pension_result WHERE id = ?",
            published);
    if (draw.winning().equals(winningOf(current))) {
      if ("MANUAL".equals(current.get("source")) && current.get("api_confirmed_at") == null) {
        jdbc.update(
            "UPDATE pension_result SET api_confirmed_at = ? WHERE id = ?",
            utc(clock.instant()),
            published);
      }
      return Outcome.SAME_AS_PUBLISHED;
    }
    List<Long> quarantined =
        jdbc.queryForList(
            "SELECT id FROM pension_result WHERE round_no = ? AND state = 'QUARANTINED'"
                + " AND first_group = ? AND first_digits = ? AND bonus_digits = ?",
            Long.class,
            draw.round(),
            draw.winning().first().group(),
            draw.winning().first().digits(),
            draw.winning().bonusDigits());
    if (!quarantined.isEmpty()) {
      jdbc.update(
          "UPDATE pension_result SET fetched_at = ? WHERE id = ?",
          utc(clock.instant()),
          quarantined.get(0));
      return Outcome.ALREADY_QUARANTINED;
    }
    long id = insert(draw.round(), draw.winning(), draw.drawDate(), "QUARANTINED", "API", null);
    jobs.enqueue(
        JobStore.OPERATOR_ALERT,
        "pension-result-quarantined:" + id,
        "{\"kind\":\"PENSION_RESULT_QUARANTINED\",\"roundNo\":" + draw.round() + "}",
        clock.instant());
    return Outcome.QUARANTINED;
  }

  /**
   * ADMIN의 결과 직접 등록(12 6.2절). 권한·재인증·사유·감사는 호출한 쪽에서 한다. 바로 게시하고 운영자 알림을 남긴다(번호는 넣지 않는다).
   *
   * @return 새 게시본 ID
   * @throws BusinessException 회차가 없으면 {@code NOT_FOUND}, 이미 게시됐으면 {@code RESULT_ALREADY_PUBLISHED},
   *     게시 버전이 다르면 {@code VERSION_CONFLICT}, 추첨 전이면 {@code DRAW_NOT_FINISHED}
   */
  public long registerManual(
      int roundNo, PensionWinning winning, long adminMemberId, long expectedPublicationVersion) {
    return tx.execute(
        status -> {
          Map<String, Object> round = findRound(roundNo);
          if (round == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "요청한 내용을 찾을 수 없습니다.");
          }
          if (round.get("published_result_id") != null) {
            throw new BusinessException(ErrorCode.RESULT_ALREADY_PUBLISHED, "이미 게시된 결과가 있습니다.");
          }
          requireVersion(round, expectedPublicationVersion);
          if (clock.instant().isBefore(instant((LocalDateTime) round.get("draw_at")))) {
            throw new BusinessException(ErrorCode.DRAW_NOT_FINISHED, "추첨 전입니다.");
          }
          LocalDate drawDate = SeoulTime.dateOf(instant((LocalDateTime) round.get("draw_at")));
          long id = insert(roundNo, winning, drawDate, "VERIFIED", "MANUAL", adminMemberId);
          publish(roundNo, id);
          jobs.enqueue(
              JobStore.OPERATOR_ALERT,
              "pension-result-manual:" + id,
              "{\"kind\":\"PENSION_RESULT_MANUAL_REGISTERED\",\"roundNo\":" + roundNo + "}",
              clock.instant());
          return id;
        });
  }

  /**
   * 격리한 결과를 새 게시본으로 승인한다(12 6.2절). 이전 게시본은 SUPERSEDED가 된다. 정정 알림은 보내지 않고, 등수가 바뀐 회원 수를 운영자에게 알린다.
   * 권한·사유·감사는 호출한 쪽에서 한다.
   *
   * @throws BusinessException 격리된 결과가 아니면 {@code NOT_FOUND}, 게시 버전이 다르면 {@code VERSION_CONFLICT}
   */
  public void approve(long resultId, long expectedPublicationVersion) {
    tx.executeWithoutResult(
        status -> {
          List<Integer> rounds =
              jdbc.queryForList(
                  "SELECT round_no FROM pension_result WHERE id = ? AND state = 'QUARANTINED'",
                  Integer.class,
                  resultId);
          if (rounds.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "요청한 내용을 찾을 수 없습니다.");
          }
          int roundNo = rounds.get(0);
          Map<String, Object> round = findRound(roundNo);
          requireVersion(round, expectedPublicationVersion);
          PensionWinning next = winningOf(resultRow(resultId));
          Object previousId = round.get("published_result_id");
          long changed = 0;
          if (previousId != null) {
            long previous = ((Number) previousId).longValue();
            changed = changedMembers(roundNo, winningOf(resultRow(previous)), next);
            jdbc.update("UPDATE pension_result SET state = 'SUPERSEDED' WHERE id = ?", previous);
          }
          jdbc.update(
              "UPDATE pension_result SET state = 'VERIFIED', published_at = ? WHERE id = ?",
              utc(clock.instant()),
              resultId);
          publish(roundNo, resultId);
          jobs.enqueue(
              JobStore.OPERATOR_ALERT,
              "pension-result-approved:" + resultId,
              "{\"kind\":\"PENSION_RESULT_CORRECTED\",\"roundNo\":"
                  + roundNo
                  + ",\"changed\":"
                  + changed
                  + "}",
              clock.instant());
        });
  }

  private long changedMembers(int roundNo, PensionWinning before, PensionWinning after) {
    Set<Long> owners = new HashSet<>();
    jdbc.query(
        "SELECT owner_subject_id, group_no, digits FROM pension_record WHERE round_no = ?",
        rs -> {
          PensionNumber ticket = PensionNumber.of(rs.getInt(2), rs.getString(3));
          if (before.rank(ticket) != after.rank(ticket)) {
            owners.add(rs.getLong(1));
          }
        },
        roundNo);
    return owners.size();
  }

  private void publish(int roundNo, long resultId) {
    jdbc.update(
        "UPDATE pension_round SET published_result_id = ?, publication_version ="
            + " publication_version + 1, first_published_at = COALESCE(first_published_at, ?)"
            + " WHERE round_no = ?",
        resultId,
        utc(clock.instant()),
        roundNo);
    if (personal) {
      jobs.enqueue(
          PersonalNotificationJobHandler.JOB,
          PersonalNotificationJobHandler.dedupeKey(PersonalNotificationJobHandler.PENSION, roundNo),
          PersonalNotificationJobHandler.payload(PersonalNotificationJobHandler.PENSION, roundNo),
          clock.instant());
    }
  }

  private long insert(
      int roundNo,
      PensionWinning winning,
      LocalDate drawDate,
      String state,
      String source,
      Long adminMemberId) {
    long revision =
        jdbc.queryForObject(
            "SELECT COALESCE(MAX(revision), 0) + 1 FROM pension_result WHERE round_no = ?",
            Long.class,
            roundNo);
    UUID publicId = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO pension_result (public_id, round_no, revision, first_group, first_digits,"
            + " bonus_digits, draw_date, state, source, registered_by_member_id, fetched_at,"
            + " published_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        bytes(publicId),
        roundNo,
        revision,
        winning.first().group(),
        winning.first().digits(),
        winning.bonusDigits(),
        drawDate,
        state,
        source,
        adminMemberId,
        utc(clock.instant()),
        "VERIFIED".equals(state) ? utc(clock.instant()) : null);
    return jdbc.queryForObject(
        "SELECT id FROM pension_result WHERE public_id = ?", Long.class, bytes(publicId));
  }

  private Map<String, Object> resultRow(long id) {
    return jdbc.queryForMap(
        "SELECT first_group, first_digits, bonus_digits FROM pension_result WHERE id = ?", id);
  }

  private static PensionWinning winningOf(Map<String, Object> row) {
    return PensionWinning.of(
        ((Number) row.get("first_group")).intValue(),
        (String) row.get("first_digits"),
        (String) row.get("bonus_digits"));
  }

  private static void requireVersion(Map<String, Object> round, long expected) {
    long version = ((Number) round.get("publication_version")).longValue();
    if (version != expected) {
      throw new BusinessException(
          ErrorCode.VERSION_CONFLICT, "결과 상태를 다시 확인해 주세요.", ErrorDetails.currentVersion(version));
    }
  }

  private Map<String, Object> findRound(int roundNo) {
    List<Map<String, Object>> rows =
        jdbc.queryForList(
            "SELECT draw_at, published_result_id, publication_version FROM pension_round"
                + " WHERE round_no = ? FOR UPDATE",
            roundNo);
    return rows.isEmpty() ? null : rows.get(0);
  }

  /** 받은 결과를 처리한 결과. */
  public enum Outcome {
    /** 처음 게시했다. */
    PUBLISHED,
    /** 게시본과 같다. */
    SAME_AS_PUBLISHED,
    /** 게시본과 달라 격리했다. */
    QUARANTINED,
    /** 같은 내용의 격리 행이 이미 있다. */
    ALREADY_QUARANTINED,
    /** 회차 행이 없다. 일정을 먼저 채워야 한다. */
    ROUND_MISSING,
    /** 원천의 추첨일이 회차 행의 추첨 날짜와 다르다. 게시하지 않고 수집 실패로 센다. */
    DATE_MISMATCH
  }
}
