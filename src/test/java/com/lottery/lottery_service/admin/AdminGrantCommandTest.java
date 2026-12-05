package com.lottery.lottery_service.admin;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.lottery.lottery_service.account.AccountStore;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class AdminGrantCommandTest {

  private static final UUID MEMBER = UUID.fromString("0b4f7d4e-8f1c-4c55-9d1e-6f7a2b3c4d5e");

  private final AdminGrants grants = mock(AdminGrants.class);
  private final AccountStore accounts = mock(AccountStore.class);

  @Test
  @DisplayName("동작을 적지 않으면 부여, revoke는 회수, reset-mfa는 2차 인증 초기화를 한다")
  void dispatchesByAction() {
    command(env().withProperty("lottery.admin.grant.role", "operator")).execute();
    command(env().withProperty("lottery.admin.grant.action", "revoke")).execute();
    command(env().withProperty("lottery.admin.grant.action", "RESET-MFA")).execute();

    verify(grants).grantByCommand(MEMBER, AdminRole.OPERATOR, "사유");
    verify(grants).revokeByCommand(MEMBER, "사유");
    verify(grants).resetMfaByCommand(MEMBER, "사유");
    verify(grants, times(2)).enrollByCommand(MEMBER);
  }

  @Test
  @DisplayName("등록 확인은 동작과 함께 줄 수 없고, 함께 주면 아무것도 바꾸지 않는다")
  void confirmCannotBeCombinedWithAction() {
    AdminGrantCommand command =
        command(
            env()
                .withProperty("lottery.admin.mfa.confirm", "123456")
                .withProperty("lottery.admin.grant.action", "grant"));

    assertThatThrownBy(command::execute).isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(grants);
  }

  @Test
  @DisplayName("모르는 동작이면 아무것도 바꾸지 않고 실패한다")
  void rejectsUnknownAction() {
    AdminGrantCommand command = command(env().withProperty("lottery.admin.grant.action", "delete"));

    assertThatThrownBy(command::execute).isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(grants);
  }

  private AdminGrantCommand command(MockEnvironment env) {
    return new AdminGrantCommand(
        grants, accounts, env, null, new PrintStream(OutputStream.nullOutputStream()));
  }

  private static MockEnvironment env() {
    return new MockEnvironment()
        .withProperty("lottery.admin.grant.member", MEMBER.toString())
        .withProperty("lottery.admin.grant.reason", "사유");
  }
}
