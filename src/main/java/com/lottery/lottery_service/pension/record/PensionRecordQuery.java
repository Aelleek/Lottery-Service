package com.lottery.lottery_service.pension.record;

import static com.lottery.lottery_service.common.db.DbValues.uuid;

import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.secret.SecretKeys;
import com.lottery.lottery_service.pension.domain.PensionNumber;
import com.lottery.lottery_service.pension.domain.PensionRank;
import com.lottery.lottery_service.pension.result.PensionResultQuery;
import com.lottery.lottery_service.pension.round.PensionRoundStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 연금복권 내 기록(12 5절). 회차별로 최근 등록 순 20개씩 준다. 기본 회차는 판매 회차다. 등수는 현재 게시본으로 계산한다(12 6.3). cursor는 (마지막
 * ID, 회차)를 주체·필터와 함께 서명한 값이라 변조하거나 다른 조건에 쓸 수 없다.
 */
@Component
public class PensionRecordQuery {

  /** 한 쪽의 기록 수. */
  public static final int PAGE_SIZE = 20;

  private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

  private final JdbcTemplate jdbc;
  private final PensionRoundStore rounds;
  private final PensionResultQuery results;
  private final SecretKeys secrets;
  private final Clock clock;

  /** 조회기를 만든다. */
  public PensionRecordQuery(
      JdbcTemplate jdbc,
      PensionRoundStore rounds,
      PensionResultQuery results,
      SecretKeys secrets,
      Clock clock) {
    this.jdbc = jdbc;
    this.rounds = rounds;
    this.results = results;
    this.secrets = secrets;
    this.clock = clock;
  }

  /**
   * 한 쪽을 읽는다.
   *
   * @param round 회차. 없으면 판매 회차
   * @param purchased 구매 표시로 거를 때
   * @param cursor 앞 쪽의 {@code nextCursor}
   * @throws BusinessException cursor가 틀리면 {@code VALIDATION_FAILED}, 회차를 고르지 않았는데 일정이 없으면 {@code
   *     SCHEDULE_UNAVAILABLE}
   */
  public Page list(long subjectId, Integer round, Boolean purchased, String cursor) {
    int selected =
        round != null
            ? round
            : rounds
                .context(clock.instant())
                .map(PensionRoundStore.Context::currentRound)
                .orElseThrow(
                    () ->
                        new BusinessException(
                            ErrorCode.SCHEDULE_UNAVAILABLE, "회차 일정을 확인할 수 없습니다."));
    String filter = selected + "|" + (purchased == null ? "-" : purchased.toString());
    Long after = cursor == null ? null : decode(cursor, subjectId, filter);
    List<Object> args = new ArrayList<>(List.of(subjectId, selected));
    StringBuilder sql =
        new StringBuilder(
            "SELECT id, public_id, group_no, digits, recommended_at IS NOT NULL AS recommended,"
                + " purchased, version FROM pension_record WHERE owner_subject_id = ? AND round_no = ?");
    if (purchased != null) {
      sql.append(" AND purchased = ?");
      args.add(purchased);
    }
    if (after != null) {
      sql.append(" AND id < ?");
      args.add(after);
    }
    sql.append(" ORDER BY id DESC LIMIT ").append(PAGE_SIZE + 1);
    PensionResultQuery.RoundResult result = results.find(selected).orElse(null);
    List<Item> items = new ArrayList<>();
    List<Long> ids = new ArrayList<>();
    jdbc.query(
        sql.toString(),
        rs -> {
          PensionNumber ticket = PensionNumber.of(rs.getInt("group_no"), rs.getString("digits"));
          ids.add(rs.getLong("id"));
          items.add(
              new Item(
                  uuid(rs.getBytes("public_id")),
                  selected,
                  ticket,
                  rs.getBoolean("recommended"),
                  rs.getBoolean("purchased"),
                  rs.getLong("version"),
                  result == null || result.winning() == null
                      ? null
                      : result.winning().rank(ticket)));
        },
        args.toArray());
    String next = null;
    if (items.size() > PAGE_SIZE) {
      items.remove(PAGE_SIZE);
      next = encode(subjectId, filter, ids.get(PAGE_SIZE - 1));
    }
    return new Page(selected, result == null ? null : result.state(), List.copyOf(items), next);
  }

  private String encode(long subjectId, String filter, long lastId) {
    String payload = ENCODER.encodeToString(Long.toString(lastId).getBytes(StandardCharsets.UTF_8));
    return payload + "." + ENCODER.encodeToString(sign(subjectId, filter, payload));
  }

  private Long decode(String cursor, long subjectId, String filter) {
    try {
      String[] parts = cursor.split("\\.", -1);
      if (parts.length != 2) {
        throw invalidCursor();
      }
      byte[] signature = DECODER.decode(parts[1]);
      boolean valid = false;
      for (byte[] candidate :
          secrets.commandToken().signWithAll(message(subjectId, filter, parts[0]))) {
        valid |= MessageDigest.isEqual(candidate, signature);
      }
      if (!valid) {
        throw invalidCursor();
      }
      return Long.parseLong(new String(DECODER.decode(parts[0]), StandardCharsets.UTF_8));
    } catch (IllegalArgumentException e) {
      throw invalidCursor();
    }
  }

  private byte[] sign(long subjectId, String filter, String payload) {
    return secrets.commandToken().sign(message(subjectId, filter, payload));
  }

  private static byte[] message(long subjectId, String filter, String payload) {
    return ("pension-record-cursor|" + subjectId + "|" + filter + "|" + payload)
        .getBytes(StandardCharsets.UTF_8);
  }

  private static BusinessException invalidCursor() {
    return new BusinessException(ErrorCode.VALIDATION_FAILED, "목록을 처음부터 다시 불러와 주세요.");
  }

  /**
   * 기록 한 줄.
   *
   * @param recordId 기록 외부 ID
   * @param round 회차
   * @param ticket 번호
   * @param recommended 추천받은 번호인지
   * @param purchased 구매 표시가 있는지
   * @param version 기록 버전
   * @param rank 게시본이 있으면 등수, 없으면 {@code null}
   */
  public record Item(
      UUID recordId,
      int round,
      PensionNumber ticket,
      boolean recommended,
      boolean purchased,
      long version,
      PensionRank rank) {}

  /**
   * 한 쪽.
   *
   * @param round 고른 회차
   * @param resultState 그 회차의 결과 상태. 회차 행이 없으면 {@code null}
   * @param items 기록
   * @param nextCursor 다음 쪽 cursor. 없으면 {@code null}
   */
  public record Page(
      int round, PensionResultQuery.State resultState, List<Item> items, String nextCursor) {}
}
