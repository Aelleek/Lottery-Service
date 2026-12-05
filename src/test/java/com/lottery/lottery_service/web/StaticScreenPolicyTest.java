package com.lottery.lottery_service.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 화면 정적 파일이 CSP({@code script-src 'self'; style-src 'self'})와 03 6.4절을 지키는지 본다. 인라인 스크립트·스타일, 인라인
 * 이벤트 처리기, 외부 주소의 스크립트, {@code innerHTML}처럼 문자열을 HTML로 넣는 코드가 없어야 한다.
 */
class StaticScreenPolicyTest {

  private static final Path STATIC = Path.of("src/main/resources/static");
  private static final Pattern INLINE_SCRIPT =
      Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
  private static final Pattern STYLE_TAG = Pattern.compile("<style\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern STYLE_ATTR =
      Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
  private static final Pattern EVENT_ATTR =
      Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
  private static final Pattern REMOTE =
      Pattern.compile("(src|href)\\s*=\\s*['\"]?(https?:)?//", Pattern.CASE_INSENSITIVE);
  private static final Pattern FORM_TARGET =
      Pattern.compile("\\s(action|formaction)\\s*=", Pattern.CASE_INSENSITIVE);
  private static final Pattern HTML_SINK =
      Pattern.compile(
          "innerHTML|outerHTML|insertAdjacentHTML|document\\.write|\\beval\\(|new Function\\(");

  @Test
  @DisplayName("HTML에는 인라인 스크립트·스타일·이벤트 처리기, 외부 주소, 폼 전송 주소가 없다")
  void htmlHasNoInlineCode() throws IOException {
    List<Path> pages = files(".html");
    assertThat(pages).isNotEmpty();
    for (Path page : pages) {
      String html = Files.readString(page);
      assertThat(INLINE_SCRIPT.matcher(html).find()).as(page + " inline script").isFalse();
      assertThat(STYLE_TAG.matcher(html).find()).as(page + " style tag").isFalse();
      assertThat(STYLE_ATTR.matcher(html).find()).as(page + " style attribute").isFalse();
      assertThat(EVENT_ATTR.matcher(html).find()).as(page + " event attribute").isFalse();
      assertThat(REMOTE.matcher(html).find()).as(page + " remote resource").isFalse();
      assertThat(FORM_TARGET.matcher(html).find()).as(page + " form target").isFalse();
    }
  }

  @Test
  @DisplayName("스크립트는 문자열을 HTML로 넣지 않는다(textContent만 쓴다)")
  void scriptsUseTextContentOnly() throws IOException {
    for (Path script : files(".js")) {
      assertThat(HTML_SINK.matcher(Files.readString(script)).find())
          .as(script.toString())
          .isFalse();
    }
  }

  private static List<Path> files(String suffix) throws IOException {
    try (Stream<Path> walk = Files.walk(STATIC)) {
      return walk.filter(p -> p.toString().endsWith(suffix)).toList();
    }
  }
}
