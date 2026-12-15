package com.lottery.lottery_service.pension.web;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lottery.lottery_service.common.error.ApiExceptionHandler;
import com.lottery.lottery_service.common.web.SecuritySignals;
import com.lottery.lottery_service.pension.round.PensionRoundStore;
import com.lottery.lottery_service.support.OpenApiContract;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PensionContextControllerTest {

  private static final Instant NOW = Instant.parse("2026-12-09T00:00:00Z");

  private final PensionRoundStore rounds = mock(PensionRoundStore.class);
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new PensionContextController(rounds, clock))
          .alwaysDo(new OpenApiContract())
          .setControllerAdvice(new ApiExceptionHandler(clock, new SecuritySignals()))
          .setMessageConverters(new JacksonJsonHttpMessageConverter())
          .build();

  @Test
  @DisplayName("판매 회차와 마감, 추천 가능 여부를 주고, 일정이 없으면 503 SCHEDULE_UNAVAILABLE")
  void context() throws Exception {
    when(rounds.context(any()))
        .thenReturn(
            Optional.of(
                new PensionRoundStore.Context(
                    345, Instant.parse("2026-12-10T08:00:00Z"), true, null)));
    mvc.perform(get("/api/v1/pension/context"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.currentRound").value(345))
        .andExpect(jsonPath("$.recommendationOpen").value(true))
        .andExpect(jsonPath("$.nextOpenAt").value(nullValue()));

    when(rounds.context(any())).thenReturn(Optional.empty());
    mvc.perform(get("/api/v1/pension/context"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("SCHEDULE_UNAVAILABLE"));
  }
}
