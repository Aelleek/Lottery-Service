package com.lottery.lottery_service.pension.result;

import static com.lottery.lottery_service.common.db.DbValues.instant;

import com.lottery.lottery_service.pension.domain.PensionWinning;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 연금복권 회차의 결과와 상태를 읽는다(12 6.3절). 판정은 저장하지 않으므로 게시본을 돌려주고 등수는 부르는 쪽이 계산한다. */
@Component
public class PensionResultQuery {

  private final JdbcTemplate jdbc;
  private final Clock clock;

  /** 조회기를 만든다. */
  public PensionResultQuery(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** 회차 결과. 회차 행이 없으면 빈 값. */
  public Optional<RoundResult> find(int roundNo) {
    List<Map<String, Object>> rows =
        jdbc.queryForList(
            "SELECT r.draw_at, d.revision, d.first_group, d.first_digits, d.bonus_digits, d.source,"
                + " d.api_confirmed_at FROM pension_round r"
                + " LEFT JOIN pension_result d ON d.id = r.published_result_id WHERE r.round_no = ?",
            roundNo);
    if (rows.isEmpty()) {
      return Optional.empty();
    }
    Map<String, Object> row = rows.get(0);
    Instant drawAt = instant((LocalDateTime) row.get("draw_at"));
    if (row.get("revision") == null) {
      State state = clock.instant().isBefore(drawAt) ? State.BEFORE_DRAW : State.CHECKING;
      return Optional.of(new RoundResult(roundNo, state, drawAt, null, null, null, null));
    }
    return Optional.of(
        new RoundResult(
            roundNo,
            State.PUBLISHED,
            drawAt,
            ((Number) row.get("revision")).intValue(),
            PensionWinning.of(
                ((Number) row.get("first_group")).intValue(),
                (String) row.get("first_digits"),
                (String) row.get("bonus_digits")),
            (String) row.get("source"),
            row.get("api_confirmed_at") == null
                ? null
                : instant((LocalDateTime) row.get("api_confirmed_at"))));
  }

  /** 결과 상태(openapi {@code PensionResultState}). */
  public enum State {
    /** 추첨 전. */
    BEFORE_DRAW,
    /** 추첨 뒤 결과 확인 중. */
    CHECKING,
    /** 게시됨. */
    PUBLISHED
  }

  /**
   * 회차 결과.
   *
   * @param round 회차
   * @param state 상태
   * @param drawAt 추첨 예정 시각
   * @param revision 게시본 revision. 게시 전이면 {@code null}
   * @param winning 당첨 번호. 게시 전이면 {@code null}
   * @param source 출처(API·MANUAL). 게시 전이면 {@code null}
   * @param apiConfirmedAt 직접 등록 결과를 원천으로 확인한 시각
   */
  public record RoundResult(
      int round,
      State state,
      Instant drawAt,
      Integer revision,
      PensionWinning winning,
      String source,
      Instant apiConfirmedAt) {}
}
