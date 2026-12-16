package com.lottery.lottery_service.pension.source;

import com.lottery.lottery_service.pension.domain.PensionWinning;
import java.time.LocalDate;

/**
 * 결과 원천이 준 한 회차의 연금복권 결과(12 6.1절).
 *
 * @param round 회차
 * @param drawDate 추첨일(서울 날짜)
 * @param winning 1등 번호와 보너스
 */
public record PensionDraw(int round, LocalDate drawDate, PensionWinning winning) {}
