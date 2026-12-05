package com.lottery.lottery_service.account.withdrawal;

import com.lottery.lottery_service.config.ReleaseMode;
import java.util.Arrays;
import java.util.Set;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 파일 삭제 기록 저장소({@link LocalFileDeletionJournal})를 쓸지. local·test 프로필이거나 개인 사용 릴리스({@code
 * personal})면 쓴다(D-052, 11 8절). 공개 출시의 운영 저장소는 호스팅을 정할 때 고른다.
 */
public class FileJournalCondition implements Condition {

  private static final Set<String> PROFILES = Set.of("local", "test");

  @Override
  public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
    return Arrays.stream(context.getEnvironment().getActiveProfiles()).anyMatch(PROFILES::contains)
        || ReleaseMode.of(context.getEnvironment()).personal();
  }

  /** 반대 조건. 파일 저장소를 쓰지 않을 때 기본 구현을 켠다. */
  public static class Not implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
      return !new FileJournalCondition().matches(context, metadata);
    }
  }
}
