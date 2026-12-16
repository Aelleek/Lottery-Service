package com.lottery.lottery_service.admin.mfa;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.zxing.qrcode.decoder.Decoder;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TerminalQrTest {

  private static final String URI =
      "otpauth://totp/Lottery%20Service?secret=JBSWY3DPEHPK3PXP&issuer=Lottery%20Service&digits=6&period=30";

  @Test
  @DisplayName("터미널 그림을 다시 칸으로 풀면 원래 주소로 읽힌다(밝은 칸이 블록, 두 줄을 한 줄에)")
  void roundTrips() throws Exception {
    List<String> lines = TerminalQr.render(URI).lines().toList();
    int width = lines.get(0).length();
    int height = lines.size() * 2;
    boolean[][] dark = new boolean[height][width];
    for (int row = 0; row < lines.size(); row++) {
      String line = lines.get(row);
      assertThat(line).hasSize(width);
      for (int x = 0; x < width; x++) {
        char c = line.charAt(x);
        dark[row * 2][x] = c == ' ' || c == '▄';
        dark[row * 2 + 1][x] = c == ' ' || c == '▀';
      }
    }
    int quiet = 2;
    int size = width - quiet * 2;
    boolean[][] modules = new boolean[size][size];
    for (int y = 0; y < size; y++) {
      System.arraycopy(dark[y + quiet], quiet, modules[y], 0, size);
    }

    assertThat(new Decoder().decode(modules).getText()).isEqualTo(URI);
  }
}
