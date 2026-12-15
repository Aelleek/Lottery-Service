package com.lottery.lottery_service.pension.recommendation;

import com.lottery.lottery_service.pension.domain.PensionNumber;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.random.RandomGenerator;

/**
 * 연금복권 추천 번호 5장을 뽑는다(12 4절). 모든 자리를 균등하게 뽑고 생성 필터·통계·패턴을 쓰지 않는다. 같은 회원·회차에 이미 기록이 있는 번호는 주지 않는다.
 *
 * <ul>
 *   <li>따로 5장({@link Mode#SEPARATE}): 장마다 조와 6자리를 따로 뽑는다. 겹치면 그 장만 다시 뽑는다.
 *   <li>세트({@link Mode#SET}): 6자리 하나를 뽑아 1~5조 다섯 장을 만든다. 하나라도 겹치면 6자리를 다시 뽑는다.
 * </ul>
 */
public final class PensionTicketGenerator {

  /** 한 번에 주는 장 수. */
  public static final int TICKETS = 5;

  /** 다시 뽑기 상한. 기록이 수백 장이어도 넘을 일이 사실상 없다(번호 공간 500만). */
  static final int MAX_DRAWS = 10_000;

  private final RandomGenerator random;

  /** 운영용. {@link SecureRandom}을 쓴다. */
  public PensionTicketGenerator() {
    this(new SecureRandom());
  }

  /** 테스트용으로 난수원을 정한다. */
  public PensionTicketGenerator(RandomGenerator random) {
    this.random = random;
  }

  /**
   * 5장을 뽑는다.
   *
   * @param mode 방식
   * @param taken 이미 기록이 있는 번호
   * @throws IllegalStateException 다시 뽑기 상한을 넘으면
   */
  public List<PensionNumber> generate(Mode mode, Set<PensionNumber> taken) {
    return mode == Mode.SET ? set(taken) : separate(taken);
  }

  private List<PensionNumber> separate(Set<PensionNumber> taken) {
    Set<PensionNumber> chosen = new HashSet<>();
    List<PensionNumber> tickets = new ArrayList<>();
    int draws = 0;
    while (tickets.size() < TICKETS) {
      if (++draws > MAX_DRAWS) {
        throw new IllegalStateException("pension ticket generation exhausted");
      }
      PensionNumber ticket =
          PensionNumber.of(
              PensionNumber.MIN_GROUP + random.nextInt(PensionNumber.MAX_GROUP), digits());
      if (!taken.contains(ticket) && chosen.add(ticket)) {
        tickets.add(ticket);
      }
    }
    return List.copyOf(tickets);
  }

  private List<PensionNumber> set(Set<PensionNumber> taken) {
    for (int draws = 0; draws < MAX_DRAWS; draws++) {
      String digits = digits();
      List<PensionNumber> tickets = new ArrayList<>();
      for (int group = PensionNumber.MIN_GROUP; group <= PensionNumber.MAX_GROUP; group++) {
        tickets.add(PensionNumber.of(group, digits));
      }
      if (tickets.stream().noneMatch(taken::contains)) {
        return List.copyOf(tickets);
      }
    }
    throw new IllegalStateException("pension ticket generation exhausted");
  }

  private String digits() {
    return String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
  }

  /** 추천 방식(12 4절, openapi {@code SEPARATE}·{@code SET}). */
  public enum Mode {
    /** 장마다 따로. */
    SEPARATE,
    /** 같은 6자리의 1~5조. */
    SET
  }
}
