package com.lottery.lottery_service.pension.record;

import static com.lottery.lottery_service.common.db.DbValues.bytes;
import static com.lottery.lottery_service.common.db.DbValues.instant;
import static com.lottery.lottery_service.common.db.DbValues.utc;
import static com.lottery.lottery_service.common.db.DbValues.uuid;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.error.ErrorDetails;
import com.lottery.lottery_service.pension.domain.PensionNumber;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 연금복권 기록(12 5절). 같은 주체·회차·조·6자리는 한 행이다. 호출한 쪽 트랜잭션 안에서 부른다. 주체 행을 먼저 잠가 같은 회원의 등록·취소·추천 저장을 차례로
 * 처리한다.
 *
 * <ul>
 *   <li>등록할 수 있는 회차: 행이 있고 판매가 시작된 회차(판매 회차, 방금 마감한 회차, 지난 회차).
 *   <li>추천받은 번호를 등록하면 구매 표시만 켠다. 이미 구매 표시가 있으면 "이미 등록"이다.
 *   <li>취소: 추천받은 번호는 구매 표시만 끄고, 직접 등록한 번호는 행을 지운다. 추천만 받은 번호는 취소할 것이 없다(버전 충돌).
 * </ul>
 */
@Component
public class PensionRecordStore {

  /** 한 요청의 최대 장 수. */
  public static final int MAX_TICKETS = 50;

  private final JdbcTemplate jdbc;
  private final Clock clock;

  /** 저장소를 만든다. */
  public PensionRecordStore(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /**
   * 한 회차의 번호를 구매 등록한다. 요청 안의 같은 번호는 하나로 합친다.
   *
   * @throws BusinessException 0장이나 50장 초과면 {@code VALIDATION_FAILED}, 회원 주체가 아니면 {@code FORBIDDEN},
   *     회차가 없거나 판매 시작 전이면 {@code ROUND_NOT_OPEN}
   */
  public List<Item> register(long subjectId, int roundNo, List<PensionNumber> tickets) {
    if (tickets.isEmpty() || tickets.size() > MAX_TICKETS) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "한 번에 1~50장까지 등록할 수 있습니다.");
    }
    lockMemberSubject(subjectId);
    requireOpenedRound(roundNo);
    Set<PensionNumber> distinct = new LinkedHashSet<>(tickets);
    Map<PensionNumber, Map<String, Object>> existing = lockExisting(subjectId, roundNo, distinct);
    Instant now = clock.instant();
    List<Item> items = new ArrayList<>();
    for (PensionNumber ticket : distinct) {
      Map<String, Object> row = existing.get(ticket);
      if (row == null) {
        UUID publicId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO pension_record (public_id, owner_subject_id, round_no, group_no, digits,"
                + " purchased, purchased_at, created_at) VALUES (?, ?, ?, ?, ?, TRUE, ?, ?)",
            bytes(publicId),
            subjectId,
            roundNo,
            ticket.group(),
            ticket.digits(),
            utc(now),
            utc(now));
        items.add(new Item(ticket, publicId, 0, Outcome.CREATED));
      } else if (Boolean.TRUE.equals(row.get("purchased"))) {
        items.add(new Item(ticket, idOf(row), versionOf(row), Outcome.ALREADY_REGISTERED));
      } else {
        jdbc.update(
            "UPDATE pension_record SET purchased = TRUE, purchased_at = ?, version = version + 1"
                + " WHERE id = ?",
            utc(now),
            row.get("id"));
        items.add(new Item(ticket, idOf(row), versionOf(row) + 1, Outcome.CONVERTED));
      }
    }
    return List.copyOf(items);
  }

  /**
   * 추천한 5장을 기록으로 저장한다. 생성기는 이미 있는 번호를 피해서 뽑으므로 여기서 겹치면 동시에 저장된 것이다.
   *
   * @return 저장한 기록의 외부 ID(장 순서)
   * @throws BusinessException 회원 주체가 아니면 {@code FORBIDDEN}
   */
  public List<UUID> saveRecommended(long subjectId, int roundNo, List<PensionNumber> tickets) {
    lockMemberSubject(subjectId);
    Instant now = clock.instant();
    List<UUID> ids = new ArrayList<>();
    for (PensionNumber ticket : tickets) {
      UUID publicId = UUID.randomUUID();
      jdbc.update(
          "INSERT INTO pension_record (public_id, owner_subject_id, round_no, group_no, digits,"
              + " recommended_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
          bytes(publicId),
          subjectId,
          roundNo,
          ticket.group(),
          ticket.digits(),
          utc(now),
          utc(now));
      ids.add(publicId);
    }
    return List.copyOf(ids);
  }

  /** 주체의 그 회차 기록 번호. 추천에서 겹침을 피하는 데 쓴다. */
  public Set<PensionNumber> taken(long subjectId, int roundNo) {
    return new HashSet<>(
        jdbc.query(
            "SELECT group_no, digits FROM pension_record WHERE owner_subject_id = ? AND round_no = ?",
            (rs, n) -> PensionNumber.of(rs.getInt(1), rs.getString(2)),
            subjectId,
            roundNo));
  }

  /**
   * 구매 등록을 취소한다. 추천받은 번호는 구매 표시만 끄고, 직접 등록한 번호는 행을 지운다.
   *
   * @throws BusinessException 본인 기록이 아니면 {@code NOT_FOUND}, 화면이 본 버전과 다르거나 구매 표시가 없으면 {@code
   *     VERSION_CONFLICT}(현재 버전 포함)
   */
  public CancelOutcome cancel(long subjectId, UUID recordPublicId, long expectedVersion) {
    lockMemberSubject(subjectId);
    List<Map<String, Object>> rows =
        jdbc.queryForList(
            "SELECT id, version, purchased, recommended_at FROM pension_record"
                + " WHERE public_id = ? AND owner_subject_id = ? FOR UPDATE",
            bytes(recordPublicId),
            subjectId);
    if (rows.isEmpty()) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "요청한 내용을 찾을 수 없습니다.");
    }
    Map<String, Object> row = rows.get(0);
    long version = versionOf(row);
    if (version != expectedVersion || !Boolean.TRUE.equals(row.get("purchased"))) {
      throw new BusinessException(
          ErrorCode.VERSION_CONFLICT, "기록을 다시 확인해 주세요.", ErrorDetails.currentVersion(version));
    }
    if (row.get("recommended_at") != null) {
      jdbc.update(
          "UPDATE pension_record SET purchased = FALSE, purchased_at = NULL, version = version + 1"
              + " WHERE id = ?",
          row.get("id"));
      return new CancelOutcome(version + 1, false);
    }
    jdbc.update("DELETE FROM pension_record WHERE id = ?", row.get("id"));
    return new CancelOutcome(version + 1, true);
  }

  private void requireOpenedRound(int roundNo) {
    List<LocalDateTime> opens =
        jdbc.queryForList(
            "SELECT sales_open_at FROM pension_round WHERE round_no = ? FOR SHARE",
            LocalDateTime.class,
            roundNo);
    if (opens.isEmpty() || clock.instant().isBefore(instant(opens.get(0)))) {
      throw new BusinessException(ErrorCode.ROUND_NOT_OPEN, "아직 등록할 수 없는 회차입니다.");
    }
  }

  /**
   * 회원 주체 행을 잠근다. 같은 회원의 등록·취소·추천을 차례로 처리한다. 호출한 쪽 트랜잭션 안에서 부른다.
   *
   * @throws BusinessException 회원 주체가 아니면 {@code FORBIDDEN}
   */
  public void lockMember(long subjectId) {
    lockMemberSubject(subjectId);
  }

  private void lockMemberSubject(long subjectId) {
    List<String> kinds =
        jdbc.queryForList(
            "SELECT kind FROM actor_subject WHERE id = ? AND state = 'ACTIVE' FOR UPDATE",
            String.class,
            subjectId);
    if (kinds.isEmpty() || !"MEMBER".equals(kinds.get(0))) {
      throw new BusinessException(ErrorCode.FORBIDDEN, "허용되지 않은 요청입니다.");
    }
  }

  private Map<PensionNumber, Map<String, Object>> lockExisting(
      long subjectId, int roundNo, Set<PensionNumber> tickets) {
    Map<PensionNumber, Map<String, Object>> found = new HashMap<>();
    for (Map<String, Object> row :
        jdbc.queryForList(
            "SELECT id, public_id, group_no, digits, purchased, version FROM pension_record"
                + " WHERE owner_subject_id = ? AND round_no = ? FOR UPDATE",
            subjectId,
            roundNo)) {
      PensionNumber ticket =
          PensionNumber.of(((Number) row.get("group_no")).intValue(), (String) row.get("digits"));
      if (tickets.contains(ticket)) {
        found.put(ticket, row);
      }
    }
    return found;
  }

  private static UUID idOf(Map<String, Object> row) {
    return uuid((byte[]) row.get("public_id"));
  }

  private static long versionOf(Map<String, Object> row) {
    return ((Number) row.get("version")).longValue();
  }

  /** 등록 결과. */
  public enum Outcome {
    /** 새 기록. */
    CREATED,
    /** 추천 기록에 구매 표시를 켰다. */
    CONVERTED,
    /** 이미 구매 표시가 있다. */
    ALREADY_REGISTERED
  }

  /**
   * 등록한 한 장.
   *
   * @param ticket 번호
   * @param recordId 기록 외부 ID
   * @param version 등록 뒤 기록 버전
   * @param outcome 결과
   */
  public record Item(PensionNumber ticket, UUID recordId, long version, Outcome outcome) {}

  /**
   * 취소 결과.
   *
   * @param version 취소 뒤 버전
   * @param recordDeleted 직접 등록 기록이라 지웠으면 {@code true}
   */
  public record CancelOutcome(long version, boolean recordDeleted) {}
}
