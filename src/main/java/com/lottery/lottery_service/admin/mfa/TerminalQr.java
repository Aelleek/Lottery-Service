package com.lottery.lottery_service.admin.mfa;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import java.util.Map;

/** 문자열을 터미널에 찍을 QR 그림으로 바꾼다. 어두운 배경의 터미널을 기준으로 밝은 칸을 블록 문자로 찍고, 두 줄을 한 줄에 담는다(위·아래 반 블록). */
public final class TerminalQr {

  private static final int QUIET_ZONE = 2;

  private TerminalQr() {}

  /** QR 그림을 줄바꿈으로 이은 문자열로 돌려준다. */
  public static String render(String text) {
    BitMatrix matrix = encode(text);
    StringBuilder out = new StringBuilder();
    for (int y = 0; y < matrix.getHeight(); y += 2) {
      for (int x = 0; x < matrix.getWidth(); x++) {
        boolean top = !matrix.get(x, y);
        boolean bottom = y + 1 < matrix.getHeight() && !matrix.get(x, y + 1);
        out.append(cell(top, bottom));
      }
      out.append('\n');
    }
    return out.toString();
  }

  static BitMatrix encode(String text) {
    try {
      return new QRCodeWriter()
          .encode(
              text,
              BarcodeFormat.QR_CODE,
              0,
              0,
              Map.of(
                  EncodeHintType.MARGIN,
                  QUIET_ZONE,
                  EncodeHintType.ERROR_CORRECTION,
                  ErrorCorrectionLevel.M,
                  EncodeHintType.CHARACTER_SET,
                  "UTF-8"));
    } catch (WriterException e) {
      throw new IllegalArgumentException("text cannot be encoded as qr", e);
    }
  }

  private static char cell(boolean top, boolean bottom) {
    if (top && bottom) {
      return '█';
    }
    if (top) {
      return '▀';
    }
    return bottom ? '▄' : ' ';
  }
}
