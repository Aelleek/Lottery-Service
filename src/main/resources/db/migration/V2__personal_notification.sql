-- 개인 사용 릴리스의 Discord 당첨 알림을 보낸 기록(docs/11-personal-release.md 6절).
-- 회원·복권 종류·회차마다 한 번만 보낸다. 탈퇴하면 그 회원의 행을 지운다.
CREATE TABLE personal_notification (
  member_id BIGINT NOT NULL,
  lottery_kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  round_no INT NOT NULL,
  sent_at DATETIME(6) NOT NULL,
  PRIMARY KEY (member_id, lottery_kind, round_no),
  CONSTRAINT fk_personal_notification_0 FOREIGN KEY (member_id) REFERENCES member (id),
  CONSTRAINT ck_personal_notification_0 CHECK (lottery_kind IN ('LOTTO','PENSION')),
  CONSTRAINT ck_personal_notification_1 CHECK (round_no > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
