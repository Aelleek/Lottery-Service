package com.lottery.lottery_service.admin;

import static com.lottery.lottery_service.common.db.DbValues.bytes;
import static com.lottery.lottery_service.common.db.DbValues.utc;

import com.lottery.lottery_service.admin.mfa.AdminMfaStore;
import com.lottery.lottery_service.common.error.BusinessException;
import com.lottery.lottery_service.common.error.ErrorCode;
import com.lottery.lottery_service.common.job.JobStore;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongConsumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 관리자 권한 부여·회수와 다중 요소 인증 초기화(C-33). 첫 ADMIN은 서버 관리 명령({@link #grantByCommand})으로, 그 뒤에는 ADMIN이 사유와
 * 함께 한다. 성공은 같은 트랜잭션에, 거부는 따로 감사 기록에 남긴다. 관리 명령의 거부는 감사에 남기지 않고 종료 코드와 서버 로그로만 남는다. 자기 자신의 역할 변경·권한
 * 회수·인증 초기화는 받지 않는다(마지막 ADMIN이 스스로 잠기는 것을 막는다). 그럴 때는 관리 명령을 쓴다.
 */
@Component
public class AdminGrants {

  private static final String TARGET = "ADMIN_GRANT";
  private static final String ENROLL_REASON = "인증 앱 등록 시작(관리 명령)";
  private static final String CONFIRM_REASON = "인증 앱 등록 확인(관리 명령)";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final AdminAccess access;
  private final AdminAuditLog audit;
  private final AdminMfaStore mfa;
  private final JobStore jobs;
  private final Clock clock;

  /** 구성 요소로 만든다. */
  public AdminGrants(
      JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager,
      AdminAccess access,
      AdminAuditLog audit,
      AdminMfaStore mfa,
      JobStore jobs,
      Clock clock) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(transactionManager);
    this.access = access;
    this.audit = audit;
    this.mfa = mfa;
    this.jobs = jobs;
    this.clock = clock;
  }

  /**
   * 서버 관리 명령으로 권한을 준다. 운영 책임자가 서버에서 실행하므로 화면 권한 확인을 하지 않는다. 감사 기록의 행위자는 대상 회원이다(행위자 컬럼이 회원을 가리켜야
   * 해서).
   *
   * @throws BusinessException 대상 회원이 없거나 ACTIVE가 아니면 {@code NOT_FOUND}
   */
  public void grantByCommand(UUID memberPublicId, AdminRole role, String reason) {
    requireReason(reason);
    tx.executeWithoutResult(
        status -> {
          long target = activeMember(memberPublicId);
          String before = currentRole(target);
          upsertGrant(target, role, null);
          audit.record(event(target, "ADMIN_GRANT_BY_COMMAND", target, reason, role, before));
          alert("ADMIN_GRANT_BY_COMMAND", role);
        });
  }

  /**
   * 서버 관리 명령으로 권한을 회수한다. ADMIN이 한 명뿐이거나 그 계정을 믿을 수 없을 때 쓴다(C-33, 07 7절 2번). 감사 기록의 행위자는 대상 회원이다.
   *
   * @throws BusinessException 대상 회원이 없거나 ACTIVE가 아니거나 권한이 없으면 {@code NOT_FOUND}
   */
  public void revokeByCommand(UUID memberPublicId, String reason) {
    byCommand(memberPublicId, reason, "ADMIN_REVOKE_BY_COMMAND", this::revokeRow);
  }

  /**
   * 서버 관리 명령으로 다중 요소 인증을 초기화한다. ADMIN이 한 명뿐인데 기기를 잃었거나 복구 코드를 다 썼을 때 쓴다(C-33). 감사 기록의 행위자는 대상 회원이다.
   *
   * @throws BusinessException 대상 회원이 없거나 ACTIVE가 아니거나 권한이 없으면 {@code NOT_FOUND}
   */
  public void resetMfaByCommand(UUID memberPublicId, String reason) {
    byCommand(
        memberPublicId, reason, "ADMIN_MFA_RESET_BY_COMMAND", t -> requireChanged(mfa.reset(t)));
  }

  /**
   * 서버 관리 명령으로 인증 앱 등록을 시작한다(D-069, 11 7절). 부여·2차 인증 초기화 명령 뒤에 부른다. 확인을 마친 등록이 이미 있으면 바꾸지 않는다.
   *
   * @return 명령 출력에 한 번만 보일 비밀값과 복구 코드, 확인 전 등록을 바꿨는지. 이미 확인을 마친 등록이 있으면 빈 값
   * @throws BusinessException 대상 회원이 없거나 ACTIVE가 아니거나 권한이 없으면 {@code NOT_FOUND}
   */
  public Optional<CommandEnrollment> enrollByCommand(UUID memberPublicId) {
    return tx.execute(
        status -> {
          long target = activeMember(memberPublicId);
          String before = currentRole(target);
          if (before == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "관리자 권한이 있는 회원이 아닙니다.");
          }
          if (mfa.enrolled(target)) {
            return Optional.empty();
          }
          boolean replaced = mfa.pending(target);
          AdminMfaStore.Enrollment enrollment = mfa.enroll(target);
          audit.record(
              event(target, "ADMIN_MFA_ENROLL_BY_COMMAND", target, ENROLL_REASON, null, before));
          return Optional.of(new CommandEnrollment(enrollment, replaced));
        });
  }

  /**
   * 관리 명령으로 시작한 등록.
   *
   * @param enrollment 비밀값과 복구 코드
   * @param replacedUnconfirmed 확인 전 등록을 이것으로 바꿨는지. 인증 앱의 이전 항목은 더 쓸 수 없다
   */
  public record CommandEnrollment(
      AdminMfaStore.Enrollment enrollment, boolean replacedUnconfirmed) {

    @Override
    public String toString() {
      return "CommandEnrollment[hidden]";
    }
  }

  /**
   * 서버 관리 명령으로 인증 앱의 첫 코드를 확인해 등록을 마친다(D-069, T80). 틀린 코드도 실패 횟수와 감사 기록(거부)에 남는다.
   *
   * @throws BusinessException 대상 회원이 없거나 ACTIVE가 아니면 {@code NOT_FOUND}
   */
  public AdminMfaStore.Outcome confirmByCommand(UUID memberPublicId, String code) {
    return tx.execute(
        status -> {
          long target = activeMember(memberPublicId);
          String before = currentRole(target);
          AdminMfaStore.Outcome outcome = mfa.confirm(target, code);
          audit.record(
              event(
                  target,
                  "ADMIN_MFA_CONFIRM_BY_COMMAND",
                  target,
                  CONFIRM_REASON,
                  null,
                  before,
                  outcome == AdminMfaStore.Outcome.OK
                      ? AdminAuditOutcome.SUCCEEDED
                      : AdminAuditOutcome.REJECTED));
          return outcome;
        });
  }

  private void byCommand(UUID memberPublicId, String reason, String action, LongConsumer apply) {
    requireReason(reason);
    tx.executeWithoutResult(
        status -> {
          long target = activeMember(memberPublicId);
          String before = currentRole(target);
          AdminRole shown = roleOf(target);
          apply.accept(target);
          audit.record(event(target, action, target, reason, null, before));
          alert(action, shown);
        });
  }

  /** ADMIN이 다른 회원에게 권한을 주거나 역할을 바꾼다. 자기 역할은 바꿀 수 없다. */
  public void grant(long actorMemberId, UUID memberPublicId, AdminRole role, String reason) {
    change(
        actorMemberId,
        memberPublicId,
        reason,
        "ADMIN_GRANT",
        true,
        target -> upsertGrant(target, role, actorMemberId),
        role);
  }

  /** ADMIN이 다른 관리자의 권한을 회수한다. 자기 자신은 회수할 수 없다. */
  public void revoke(long actorMemberId, UUID memberPublicId, String reason) {
    change(actorMemberId, memberPublicId, reason, "ADMIN_REVOKE", true, this::revokeRow, null);
  }

  /** ADMIN이 다른 관리자의 다중 요소 인증을 초기화한다(기기 분실, 복구 코드 소진). 자기 자신은 할 수 없다. */
  public void resetMfa(long actorMemberId, UUID memberPublicId, String reason) {
    change(
        actorMemberId,
        memberPublicId,
        reason,
        "ADMIN_MFA_RESET",
        true,
        target -> requireChanged(mfa.reset(target)),
        null);
  }

  private void change(
      long actor,
      UUID memberPublicId,
      String reason,
      String action,
      boolean notSelf,
      LongConsumer apply,
      AdminRole role) {
    requireReason(reason);
    try {
      tx.executeWithoutResult(
          status -> {
            access.require(actor, AdminRole.ADMIN);
            long target = activeMember(memberPublicId);
            if (notSelf && target == actor) {
              throw new BusinessException(ErrorCode.FORBIDDEN, "자기 자신에게는 할 수 없습니다.");
            }
            String before = currentRole(target);
            AdminRole shown = role != null ? role : roleOf(target);
            apply.accept(target);
            audit.record(event(actor, action, target, reason, role, before));
            alert(action, shown);
          });
    } catch (BusinessException e) {
      audit.recordIndependently(
          new AdminAuditEvent(
              actor,
              action,
              TARGET,
              memberPublicId.toString(),
              reason,
              null,
              null,
              AdminAuditOutcome.REJECTED));
      throw e;
    }
  }

  /** 운영자에게 사건 종류와 역할만 알린다(07 2.1). 회원 ID와 사유는 넣지 않는다. 역할은 부여면 새 역할, 회수·2차 인증 초기화면 바꾸기 전 역할이다. */
  private void alert(String action, AdminRole role) {
    jobs.enqueue(
        JobStore.OPERATOR_ALERT,
        "admin-change:" + UUID.randomUUID(),
        "{\"kind\":\"ADMIN_CHANGE\",\"action\":\""
            + action
            + "\",\"role\":"
            + (role == null ? "null" : "\"" + role.name() + "\"")
            + "}",
        clock.instant());
  }

  private void revokeRow(long target) {
    requireChanged(
        jdbc.update(
            "UPDATE admin_grant SET revoked_at = ? WHERE member_id = ? AND revoked_at IS NULL",
            utc(clock.instant()),
            target));
  }

  private static void requireChanged(int rows) {
    if (rows != 1) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "관리자 권한이 있는 회원이 아닙니다.");
    }
  }

  private static void requireReason(String reason) {
    if (reason == null || reason.isBlank() || reason.length() > 500) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "사유를 1~500자로 적어 주세요.");
    }
  }

  /** 권한을 주거나 바꾼다. 회수된 권한을 다시 주면 이전 2차 인증 등록을 지워 새로 등록하게 한다. */
  private void upsertGrant(long target, AdminRole role, Long grantedBy) {
    jdbc.update(
        "INSERT INTO admin_grant (member_id, role, granted_at, granted_by_member_id)"
            + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE"
            + " mfa_secret = IF(revoked_at IS NULL, mfa_secret, NULL),"
            + " mfa_key_version = IF(revoked_at IS NULL, mfa_key_version, NULL),"
            + " mfa_enrolled_at = IF(revoked_at IS NULL, mfa_enrolled_at, NULL),"
            + " mfa_last_step = IF(revoked_at IS NULL, mfa_last_step, NULL),"
            + " mfa_failed_count = IF(revoked_at IS NULL, mfa_failed_count, 0),"
            + " mfa_locked_until = IF(revoked_at IS NULL, mfa_locked_until, NULL),"
            + " mfa_recovery_hashes = IF(revoked_at IS NULL, mfa_recovery_hashes, NULL),"
            + " role = VALUES(role), granted_at = VALUES(granted_at), granted_by_member_id ="
            + " VALUES(granted_by_member_id), revoked_at = NULL",
        target,
        role.name(),
        utc(clock.instant()),
        grantedBy);
  }

  private long activeMember(UUID publicId) {
    List<Long> found =
        jdbc.queryForList(
            "SELECT id FROM member WHERE public_id = ? AND state = 'ACTIVE'",
            Long.class,
            (Object) bytes(publicId));
    if (found.isEmpty()) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "회원을 찾을 수 없습니다.");
    }
    return found.get(0);
  }

  /** 감사 기록. 대상 키는 거절 기록과 같은 회원 공개 ID이고, 바꾸기 전 역할(회수됐으면 null)을 남긴다. */
  private AdminAuditEvent event(
      long actor, String action, long target, String reason, AdminRole role, String before) {
    return event(actor, action, target, reason, role, before, AdminAuditOutcome.SUCCEEDED);
  }

  private AdminAuditEvent event(
      long actor,
      String action,
      long target,
      String reason,
      AdminRole role,
      String before,
      AdminAuditOutcome outcome) {
    String after = role == null ? null : "{\"role\":\"" + role.name() + "\"}";
    return new AdminAuditEvent(
        actor,
        action,
        TARGET,
        jdbc.queryForObject(
            "SELECT BIN_TO_UUID(public_id) FROM member WHERE id = ?", String.class, target),
        reason,
        before,
        after,
        outcome);
  }

  private AdminRole roleOf(long target) {
    List<String> roles =
        jdbc.queryForList(
            "SELECT role FROM admin_grant WHERE member_id = ? AND revoked_at IS NULL",
            String.class,
            target);
    return roles.isEmpty() ? null : AdminRole.valueOf(roles.get(0));
  }

  private String currentRole(long target) {
    List<String> roles =
        jdbc.queryForList(
            "SELECT role FROM admin_grant WHERE member_id = ? AND revoked_at IS NULL FOR UPDATE",
            String.class,
            target);
    return roles.isEmpty() ? null : "{\"role\":\"" + roles.get(0) + "\"}";
  }
}
