package com.lottery.lottery_service.pension.recommendation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lottery.lottery_service.pension.domain.PensionNumber;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PensionTicketGeneratorTest {

  @Test
  @DisplayName("T71: 세트의 6자리 중 3조 번호가 이미 기록에 있으면 6자리를 다시 뽑아 다섯 장 모두 새 번호로 준다")
  void setRedrawsWholeDigitsOnAnyCollision() {
    PensionTicketGenerator generator = new PensionTicketGenerator(scripted(48_217, 123_456));

    List<PensionNumber> tickets =
        generator.generate(PensionTicketGenerator.Mode.SET, Set.of(PensionNumber.of(3, "048217")));

    assertThat(tickets)
        .containsExactly(
            PensionNumber.of(1, "123456"),
            PensionNumber.of(2, "123456"),
            PensionNumber.of(3, "123456"),
            PensionNumber.of(4, "123456"),
            PensionNumber.of(5, "123456"));
  }

  @Test
  @DisplayName("따로 5장은 겹치는 장만 다시 뽑고, 같은 요청 안에서도 같은 장을 두 번 주지 않는다. 앞자리 0을 지킨다")
  void separateRedrawsOnlyCollidingTicket() {
    PensionTicketGenerator generator =
        new PensionTicketGenerator(scripted(0, 7, 0, 7, 0, 7, 1, 8, 2, 9, 3, 10, 4, 11));

    List<PensionNumber> tickets =
        generator.generate(
            PensionTicketGenerator.Mode.SEPARATE, Set.of(PensionNumber.of(1, "000007")));

    assertThat(tickets)
        .containsExactly(
            PensionNumber.of(2, "000008"),
            PensionNumber.of(3, "000009"),
            PensionNumber.of(4, "000010"),
            PensionNumber.of(5, "000011"),
            PensionNumber.of(2, "000011"));
    assertThat(new HashSet<>(tickets)).hasSize(5).doesNotContain(PensionNumber.of(1, "000007"));
  }

  @Test
  @DisplayName("고정 seed로 많이 뽑으면 조 1~5와 6자리 각 자리 0~9가 모두 나오고 기록과 겹치지 않는다")
  void coversWholeSpaceWithoutTaken() {
    PensionTicketGenerator generator = new PensionTicketGenerator(new SplittableRandom(7));
    Set<PensionNumber> taken = new HashSet<>();
    Set<Integer> groups = new HashSet<>();
    List<Set<Character>> positions =
        List.of(
            new HashSet<>(),
            new HashSet<>(),
            new HashSet<>(),
            new HashSet<>(),
            new HashSet<>(),
            new HashSet<>());
    for (int i = 0; i < 200; i++) {
      for (PensionNumber ticket : generator.generate(PensionTicketGenerator.Mode.SEPARATE, taken)) {
        assertThat(taken.add(ticket)).isTrue();
        groups.add(ticket.group());
        for (int p = 0; p < 6; p++) {
          positions.get(p).add(ticket.digits().charAt(p));
        }
      }
    }
    assertThat(groups).containsExactlyInAnyOrder(1, 2, 3, 4, 5);
    assertThat(positions).allSatisfy(seen -> assertThat(seen).hasSize(10));
  }

  @Test
  @DisplayName("다시 뽑기 상한을 넘으면 실패한다")
  void giveUpAfterLimit() {
    PensionTicketGenerator generator = new PensionTicketGenerator(scripted(5));
    assertThatThrownBy(
            () ->
                generator.generate(
                    PensionTicketGenerator.Mode.SET, Set.of(PensionNumber.of(1, "000005"))))
        .isInstanceOf(IllegalStateException.class);
  }

  /** 정해진 값을 차례로 돌려주는 난수원. 다 쓰면 마지막 값을 되풀이한다. 조는 1 + 값 % 5다. */
  private static RandomGenerator scripted(int... values) {
    Deque<Integer> queue = new ArrayDeque<>();
    for (int v : values) {
      queue.add(v);
    }
    return new RandomGenerator() {
      private int last = values[values.length - 1];

      @Override
      public long nextLong() {
        throw new UnsupportedOperationException();
      }

      @Override
      public int nextInt(int bound) {
        int value = queue.isEmpty() ? last : queue.poll();
        last = value;
        return value % bound;
      }
    };
  }
}
