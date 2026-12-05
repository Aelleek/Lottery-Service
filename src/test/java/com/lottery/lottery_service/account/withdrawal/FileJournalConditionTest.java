package com.lottery.lottery_service.account.withdrawal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.mock.env.MockEnvironment;

class FileJournalConditionTest {

  @Test
  @DisplayName("local·test 프로필이거나 personal 모드면 파일 삭제 기록을 쓰고, 운영 public 모드면 쓰지 않는다")
  void choosesFileJournal() {
    assertThat(matches(new MockEnvironment())).isFalse();
    MockEnvironment local = new MockEnvironment();
    local.setActiveProfiles("local");
    assertThat(matches(local)).isTrue();
    assertThat(matches(new MockEnvironment().withProperty("lottery.release-mode", "personal")))
        .isTrue();
    assertThat(matches(new MockEnvironment().withProperty("lottery.release-mode", "public")))
        .isFalse();
    assertThat(
            new FileJournalCondition.Not()
                .matches(
                    context(new MockEnvironment().withProperty("lottery.release-mode", "personal")),
                    null))
        .isFalse();
  }

  private static boolean matches(MockEnvironment env) {
    return new FileJournalCondition().matches(context(env), null);
  }

  private static ConditionContext context(MockEnvironment env) {
    ConditionContext context = mock(ConditionContext.class);
    when(context.getEnvironment()).thenReturn(env);
    return context;
  }
}
