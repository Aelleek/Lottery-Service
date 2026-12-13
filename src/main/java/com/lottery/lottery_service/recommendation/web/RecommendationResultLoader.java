package com.lottery.lottery_service.recommendation.web;

import com.lottery.lottery_service.common.command.CommandResultLoader;
import com.lottery.lottery_service.recommendation.RecommendationCommandService;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 끝난 추천 명령의 처음 5세트를 openapi {@code RecommendationData} 모양으로 명령 조회에 준다. */
@Component
public class RecommendationResultLoader implements CommandResultLoader {

  private final RecommendationCommandService commands;

  /** 로더를 만든다. */
  public RecommendationResultLoader(RecommendationCommandService commands) {
    this.commands = commands;
  }

  @Override
  public String operation() {
    return RecommendationCommandService.OPERATION;
  }

  @Override
  public Object load(
      long subjectId, UUID operationPublicId, UUID resourcePublicId, String completionCode) {
    return RecommendationController.toData(
        commands.load(subjectId, operationPublicId, resourcePublicId, completionCode));
  }
}
