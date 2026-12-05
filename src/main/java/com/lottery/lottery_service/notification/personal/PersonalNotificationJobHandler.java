package com.lottery.lottery_service.notification.personal;

import static com.lottery.lottery_service.common.db.DbValues.instant;
import static com.lottery.lottery_service.common.db.DbValues.utc;

import com.lottery.lottery_service.account.access.LoginAllowlist;
import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.common.job.JobHandler;
import com.lottery.lottery_service.common.job.JobLease;
import com.lottery.lottery_service.common.job.JobStep;
import com.lottery.lottery_service.common.time.SeoulTime;
import com.lottery.lottery_service.config.ReleaseMode;
import com.lottery.lottery_service.notification.NotificationTarget;
import com.lottery.lottery_service.notification.NotificationTargetQuery;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 개인 사용 릴리스의 Discord 당첨 알림 job(11 6절, D-067). 결과를 게시한 트랜잭션에서 회차마다 하나 등록되고, 판정이 끝나면 대상 회원마다 한 건씩
 * 보낸다. 보낸 것은 {@code personal_notification}에 남겨 다시 실행해도 두 번 보내지 않는다.
 *
 * <ul>
 *   <li>실패하면 1분, 5분, 30분, 그다음 1시간 간격으로 다시 시도한다. 429면 Discord의 {@code Retry-After}를 따른다.
 *   <li>추첨 다음 날 12:00(서울)까지 못 보내면 DEAD로 끝내고 운영자 알림이 남는다.
 *   <li>메시지에는 번호를 넣지 않는다. 같은 채널을 여러 사람이 볼 수 있기 때문이다.
 * </ul>
 */
@Slf4j
@Component
public class PersonalNotificationJobHandler implements JobHandler {

  /** job 종류. */
  public static final String JOB = "PERSONAL_NOTIFICATION";

  /** 로또 종류 값. */
  public static final String LOTTO = "LOTTO";

  /** 연금복권 종류 값. 보내는 일은 단계 14에서 더한다. 그 전에는 job이 보내지 않고 끝난다. */
  public static final String PENSION = "PENSION";

  /** 판정을 기다릴 때 다시 볼 간격. */
  static final Duration EVALUATION_WAIT = Duration.ofMinutes(1);

  private static final List<Duration> BACKOFF =
      List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30));
  private static final Duration LAST_BACKOFF = Duration.ofHours(1);
  private static final LocalTime DEADLINE = LocalTime.NOON;
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final NotificationTargetQuery targets;
  private final PersonalWebhook webhook;
  private final LoginAllowlist allowlist;
  private final Clock clock;
  private final String appUrl;

  /** 처리기를 만든다. {@code personal}인데 웹훅이 없으면 시작 로그에 경고를 남긴다. */
  public PersonalNotificationJobHandler(
      JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager,
      NotificationTargetQuery targets,
      PersonalWebhook webhook,
      LoginAllowlist allowlist,
      Clock clock,
      ReleaseMode mode,
      @Value("${lottery.personal.app-url:}") String appUrl) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(transactionManager);
    this.targets = targets;
    this.webhook = webhook;
    this.allowlist = allowlist;
    this.clock = clock;
    this.appUrl = appUrl == null ? "" : appUrl.strip();
    if (mode.personal() && !webhook.configured()) {
      log.warn("personal discord webhook is not configured; win notifications are off");
    }
  }

  /** 게시 트랜잭션에서 등록할 job의 중복 키. 회차·종류마다 하나다. */
  public static String dedupeKey(String kind, int roundNo) {
    return "personal:" + kind + ":" + roundNo;
  }

  /** 등록할 job의 payload. */
  public static String payload(String kind, int roundNo) {
    return "{\"kind\":\"" + kind + "\",\"roundNo\":" + roundNo + "}";
  }

  @Override
  public String type() {
    return JOB;
  }

  @Override
  public boolean transactional() {
    return false;
  }

  @Override
  public JobStep step(JobLease lease, String cursorJson) {
    JsonNode payload = MAPPER.readTree(lease.payload());
    String kind = payload.path("kind").asString();
    int roundNo = payload.path("roundNo").asInt();
    int failures = cursorJson == null ? 0 : MAPPER.readTree(cursorJson).path("failures").asInt();
    if (!LOTTO.equals(kind) || !webhook.configured()) {
      return new JobStep.Done();
    }
    List<Map<String, Object>> rounds =
        jdbc.queryForList(
            "SELECT draw_at, cutoff_state, published_result_id FROM lotto_round WHERE round_no = ?",
            roundNo);
    if (rounds.isEmpty() || rounds.get(0).get("published_result_id") == null) {
      return new JobStep.Done();
    }
    Instant now = clock.instant();
    Instant deadline = deadline(instant((LocalDateTime) rounds.get(0).get("draw_at")));
    if (!"SEALED".equals(rounds.get(0).get("cutoff_state")) || unevaluated(roundNo) > 0) {
      return retry(now, deadline, now.plus(EVALUATION_WAIT), "EVALUATION_PENDING", failures);
    }
    for (NotificationTarget target : targets.targets(roundNo)) {
      if (sent(target.memberId(), kind, roundNo)) {
        continue;
      }
      PersonalWebhook.Result result = webhook.send(message(target, roundNo));
      if (!result.sent()) {
        Duration wait = result.retryAfter().orElse(backoff(failures));
        return retry(now, deadline, clock.instant().plus(wait), result.errorCode(), failures + 1);
      }
      tx.executeWithoutResult(
          status ->
              jdbc.update(
                  "INSERT IGNORE INTO personal_notification"
                      + " (member_id, lottery_kind, round_no, sent_at) VALUES (?, ?, ?, ?)",
                  target.memberId(),
                  kind,
                  roundNo,
                  utc(clock.instant())));
    }
    return new JobStep.Done();
  }

  /** 추첨 다음 날 12:00(서울). 이때까지 못 보내면 그만둔다. */
  static Instant deadline(Instant drawAt) {
    return SeoulTime.dateOf(drawAt).plusDays(1).atTime(DEADLINE).atZone(SeoulTime.ZONE).toInstant();
  }

  static Duration backoff(int failures) {
    return failures < BACKOFF.size() ? BACKOFF.get(failures) : LAST_BACKOFF;
  }

  private static JobStep retry(
      Instant now, Instant deadline, Instant next, String errorCode, int failures) {
    if (!now.isBefore(deadline)) {
      return new JobStep.Dead(errorCode);
    }
    Instant at = next.isAfter(deadline) ? deadline : next;
    return new JobStep.RetryAt(at, errorCode, "{\"failures\":" + failures + "}");
  }

  private long unevaluated(int roundNo) {
    Long count =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM lotto_record l JOIN lotto_round r ON r.round_no = l.round_no"
                + " JOIN actor_subject s ON s.id = l.owner_subject_id AND s.kind = 'MEMBER'"
                + " WHERE l.round_no = ? AND l.deleted_at IS NULL AND l.created_at < r.cutoff_close_at"
                + " AND NOT EXISTS (SELECT 1 FROM winning_evaluation e WHERE e.record_id = l.id"
                + " AND e.result_id = r.published_result_id AND e.record_version = l.version)",
            Long.class,
            roundNo);
    return count == null ? 0 : count;
  }

  private boolean sent(long memberId, String kind, int roundNo) {
    Integer found =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM personal_notification WHERE member_id = ? AND lottery_kind = ?"
                + " AND round_no = ?",
            Integer.class,
            memberId,
            kind,
            roundNo);
    return found != null && found > 0;
  }

  String message(NotificationTarget target, int roundNo) {
    Map<String, Integer> counts = new TreeMap<>();
    for (NotificationTarget.Item item : target.records()) {
      String key = (item.purchased() ? "1구매 " : "2추천 ") + (item.rank().ordinal() + 1) + "등";
      counts.merge(key, 1, Integer::sum);
    }
    StringBuilder ranks = new StringBuilder();
    counts.forEach(
        (key, count) -> {
          if (ranks.length() > 0) {
            ranks.append(", ");
          }
          ranks.append(key.substring(1)).append(' ').append(count).append("건");
        });
    String text =
        String.format(
            Locale.ROOT,
            "[당첨 알림] %s님, 로또 %d회 결과: %s.",
            displayName(target.memberId()),
            roundNo,
            ranks);
    return appUrl.isEmpty() ? text : text + " 확인: " + appUrl;
  }

  private String displayName(long memberId) {
    List<Optional<String>> names =
        jdbc.query(
            "SELECT provider, provider_user_id FROM oauth_account WHERE member_id = ? ORDER BY id",
            (rs, n) ->
                allowlist.displayName(
                    OAuthProvider.valueOf(rs.getString(1)),
                    new String(rs.getBytes(2), StandardCharsets.UTF_8)),
            memberId);
    return names.stream().flatMap(Optional::stream).findFirst().orElse("회원");
  }
}
