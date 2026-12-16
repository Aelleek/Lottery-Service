package com.lottery.lottery_service.account.access;

import com.lottery.lottery_service.auth.OAuthProvider;
import com.lottery.lottery_service.config.ReleaseMode;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 개인 사용 릴리스의 가입 허용 목록(11 4절). 목록은 {@code config/access.yml}의 {@code lottery.access.allowed}다.
 * {@code personal} 모드에서 목록이 비었거나 항목이 잘못됐으면 앱이 뜨지 않는다. {@code public} 모드에서는 모두 허용한다.
 */
@Slf4j
@Component
public class LoginAllowlist {

  /** 설정 키. */
  public static final String PROPERTY = "lottery.access.allowed";

  private final ReleaseMode mode;
  private final Map<Key, Entry> entries;

  /** 설정에서 목록을 읽는다. */
  @Autowired
  public LoginAllowlist(ReleaseMode mode, Environment env) {
    this(
        mode,
        Binder.get(env).bind(PROPERTY, Bindable.listOf(RawEntry.class)).orElse(List.of()).stream()
            .map(RawEntry::toEntry)
            .toList());
  }

  /**
   * 목록으로 만든다.
   *
   * @throws IllegalStateException {@code personal}인데 목록이 비었거나, 같은 (제공자, 제공자 사용자 ID)가 두 번 있을 때
   */
  public LoginAllowlist(ReleaseMode mode, List<Entry> entries) {
    this.mode = mode;
    this.entries =
        entries.stream()
            .collect(
                Collectors.toUnmodifiableMap(
                    e -> new Key(e.provider(), e.providerUserId()),
                    Function.identity(),
                    (a, b) -> {
                      throw new IllegalStateException(PROPERTY + " has a duplicate entry");
                    }));
    if (mode.personal() && this.entries.isEmpty()) {
      throw new IllegalStateException(
          "personal release mode needs a non-empty " + PROPERTY + " (config/access.yml)");
    }
    if (mode.personal()) {
      log.info("login allowlist entries: {}", this.entries.size());
    }
  }

  /** 이 계정이 로그인할 수 있는지. {@code public}이면 늘 참이다. */
  public boolean allows(OAuthProvider provider, String providerUserId) {
    return !mode.personal() || entries.containsKey(new Key(provider, providerUserId));
  }

  /** 목록 항목의 표시 이름. 목록에 없으면 빈 값. */
  public Optional<String> displayName(OAuthProvider provider, String providerUserId) {
    return Optional.ofNullable(entries.get(new Key(provider, providerUserId)))
        .map(Entry::displayName);
  }

  /**
   * 목록 항목.
   *
   * @param provider 제공자
   * @param providerUserId 제공자 사용자 ID
   * @param displayName 표시 이름(Discord 개인 알림에 쓴다)
   */
  public record Entry(OAuthProvider provider, String providerUserId, String displayName) {

    /** 비어 있는 값은 받지 않는다. */
    public Entry {
      if (provider == null
          || providerUserId == null
          || providerUserId.isBlank()
          || providerUserId.length() > 255
          || displayName == null
          || displayName.isBlank()
          || displayName.length() > 40) {
        throw new IllegalStateException(
            PROPERTY + " entry needs provider, provider-user-id and display-name (1-40 chars)");
      }
    }
  }

  /**
   * 설정 파일의 한 줄.
   *
   * @param provider 제공자 등록 이름(예: google)
   * @param providerUserId 제공자 사용자 ID
   * @param displayName 표시 이름
   */
  public record RawEntry(String provider, String providerUserId, String displayName) {

    Entry toEntry() {
      OAuthProvider parsed =
          OAuthProvider.fromRegistrationId(provider)
              .orElseThrow(() -> new IllegalStateException(PROPERTY + " has unknown provider"));
      return new Entry(
          parsed,
          providerUserId == null ? null : providerUserId.trim(),
          displayName == null ? null : displayName.trim());
    }
  }

  private record Key(OAuthProvider provider, String providerUserId) {}
}
