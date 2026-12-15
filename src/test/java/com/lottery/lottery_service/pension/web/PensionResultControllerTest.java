package com.lottery.lottery_service.pension.web;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lottery.lottery_service.common.error.ApiExceptionHandler;
import com.lottery.lottery_service.common.web.SecuritySignals;
import com.lottery.lottery_service.pension.domain.PensionWinning;
import com.lottery.lottery_service.pension.result.PensionResultQuery;
import com.lottery.lottery_service.support.OpenApiContract;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PensionResultControllerTest {

  private static final Instant DRAW = Instant.parse("2026-12-03T10:05:00Z");

  private final PensionResultQuery query = mock(PensionResultQuery.class);
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    when(query.find(anyInt())).thenReturn(Optional.empty());
    mvc =
        MockMvcBuilders.standaloneSetup(new PensionResultController(query))
            .alwaysDo(new OpenApiContract())
            .setControllerAdvice(
                new ApiExceptionHandler(Clock.fixed(DRAW, ZoneOffset.UTC), new SecuritySignals()))
            .setMessageConverters(new JacksonJsonHttpMessageConverter())
            .build();
  }

  @Test
  @DisplayName("게시된 회차는 1등 번호(앞자리 0 유지), 보너스, 출처, 등수표 8줄을 준다. 없는 회차는 404")
  void published() throws Exception {
    when(query.find(344))
        .thenReturn(
            Optional.of(
                new PensionResultQuery.RoundResult(
                    344,
                    PensionResultQuery.State.PUBLISHED,
                    DRAW,
                    1,
                    PensionWinning.of(2, "980317", "023986"),
                    "MANUAL",
                    null)));

    mvc.perform(get("/api/v1/pension/rounds/344/result"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("PUBLISHED"))
        .andExpect(jsonPath("$.first.group").value(2))
        .andExpect(jsonPath("$.first.digits").value("980317"))
        .andExpect(jsonPath("$.bonusDigits").value("023986"))
        .andExpect(jsonPath("$.source").value("MANUAL"))
        .andExpect(jsonPath("$.apiConfirmedAt").value(nullValue()))
        .andExpect(jsonPath("$.prizes", hasSize(8)))
        .andExpect(jsonPath("$.prizes[2].rank").value("BONUS"));
    mvc.perform(get("/api/v1/pension/rounds/999/result")).andExpect(status().isNotFound());
  }

  @Test
  @DisplayName("T75: 발표 전 회차의 즉시 확인은 상태(추첨 전·확인 중)만 주고 등수는 null이다. 낙첨으로 바꾸지 않는다")
  void checkBeforePublication() throws Exception {
    when(query.find(345))
        .thenReturn(
            Optional.of(
                new PensionResultQuery.RoundResult(
                    345, PensionResultQuery.State.CHECKING, DRAW, null, null, null, null)));

    mvc.perform(
            post("/api/v1/pension/check")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"round\":345,\"tickets\":[{\"group\":1,\"digits\":\"000001\"}]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("CHECKING"))
        .andExpect(jsonPath("$.items[0].ticket.digits").value("000001"))
        .andExpect(jsonPath("$.items[0].rank").value(nullValue()));
  }

  @Test
  @DisplayName("게시된 회차의 즉시 확인은 장마다 등수를 준다(344회 공식 확인 결과와 같음)")
  void checkPublished() throws Exception {
    when(query.find(344))
        .thenReturn(
            Optional.of(
                new PensionResultQuery.RoundResult(
                    344,
                    PensionResultQuery.State.PUBLISHED,
                    DRAW,
                    1,
                    PensionWinning.of(2, "980317", "023986"),
                    "API",
                    null)));

    mvc.perform(
            post("/api/v1/pension/check")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"round\":344,\"tickets\":[{\"group\":2,\"digits\":\"980317\"},"
                        + "{\"group\":4,\"digits\":\"023986\"},{\"group\":2,\"digits\":\"980000\"}]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].rank").value("FIRST"))
        .andExpect(jsonPath("$.items[1].rank").value("BONUS"))
        .andExpect(jsonPath("$.items[2].rank").value("NONE"));
  }

  @Test
  @DisplayName("없는 회차, 0장·21장, 조 6, 6자리가 아닌 번호는 400이고 오류에 입력 번호를 넣지 않는다")
  void rejectsBadInput() throws Exception {
    String twentyOne =
        "{\"round\":344,\"tickets\":["
            + String.join(
                ",", java.util.Collections.nCopies(21, "{\"group\":1,\"digits\":\"000001\"}"))
            + "]}";
    for (String body :
        new String[] {
          "{\"round\":999,\"tickets\":[{\"group\":1,\"digits\":\"000001\"}]}",
          "{\"round\":344,\"tickets\":[]}",
          twentyOne,
          "{\"round\":344,\"tickets\":[{\"group\":6,\"digits\":\"000001\"}]}",
          "{\"round\":344,\"tickets\":[{\"group\":1,\"digits\":\"12345\"}]}"
        }) {
      mvc.perform(
              post("/api/v1/pension/check").contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isBadRequest())
          .andExpect(
              result ->
                  org.assertj.core.api.Assertions.assertThat(
                          result.getResponse().getContentAsString())
                      .doesNotContain("12345")
                      .doesNotContain("000001"));
    }
  }
}
