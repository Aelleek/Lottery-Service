-- 연금복권720+ 회차, 결과, 기록(docs/12-pension-lottery.md 8절).
-- 등수별 금액과 당첨 매수는 두지 않는다. 판정은 저장하지 않고 조회할 때 게시본으로 계산한다(12 6.3).

-- 회차 일정과 게시 상태. first_published_at은 revision 1을 게시한 시각이고 알림 대상의 기준이다(12 7절).
CREATE TABLE pension_round (
  round_no INT NOT NULL PRIMARY KEY,
  sales_open_at DATETIME(6) NOT NULL,
  sales_close_at DATETIME(6) NOT NULL,
  draw_at DATETIME(6) NOT NULL,
  publication_version BIGINT NOT NULL DEFAULT 0,
  published_result_id BIGINT NULL,
  first_published_at DATETIME(6) NULL,
  CONSTRAINT ck_pension_round_0 CHECK (round_no > 0),
  CONSTRAINT ck_pension_round_1 CHECK (sales_open_at < sales_close_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 결과 원천이나 관리자 직접 등록으로 받은 결과. 6자리는 앞자리 0을 지키려고 문자열이다.
CREATE TABLE pension_result (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  public_id BINARY(16) NOT NULL UNIQUE,
  round_no INT NOT NULL,
  revision BIGINT NOT NULL,
  first_group TINYINT NOT NULL,
  first_digits CHAR(6) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  bonus_digits CHAR(6) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  draw_date DATE NOT NULL,
  state VARCHAR(20) NOT NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'API',
  registered_by_member_id BIGINT NULL,
  api_confirmed_at DATETIME(6) NULL,
  fetched_at DATETIME(6) NOT NULL,
  published_at DATETIME(6) NULL,
  UNIQUE KEY uq_pension_result_revision (round_no, revision),
  UNIQUE KEY uq_pension_result_round (id, round_no),
  CONSTRAINT fk_pension_result_0 FOREIGN KEY (round_no) REFERENCES pension_round (round_no),
  CONSTRAINT fk_pension_result_1 FOREIGN KEY (registered_by_member_id) REFERENCES member (id),
  CONSTRAINT ck_pension_result_0 CHECK (state IN ('VERIFIED','QUARANTINED','SUPERSEDED')),
  CONSTRAINT ck_pension_result_1 CHECK (first_group BETWEEN 1 AND 5),
  CONSTRAINT ck_pension_result_2 CHECK (REGEXP_LIKE(first_digits, '^[0-9]{6}$')),
  CONSTRAINT ck_pension_result_3 CHECK (REGEXP_LIKE(bonus_digits, '^[0-9]{6}$')),
  CONSTRAINT ck_pension_result_4 CHECK (first_digits <> bonus_digits),
  CONSTRAINT ck_pension_result_5 CHECK (source IN ('API','MANUAL')),
  CONSTRAINT ck_pension_result_6 CHECK ((source='API' AND registered_by_member_id IS NULL) OR (source='MANUAL' AND registered_by_member_id IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

ALTER TABLE pension_round ADD CONSTRAINT fk_pension_round_published FOREIGN KEY (published_result_id, round_no) REFERENCES pension_result (id, round_no);

-- 같은 주체·회차·조·6자리는 한 행이다. 추천받았거나 구매 표시가 있어야 한다.
CREATE TABLE pension_record (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  public_id BINARY(16) NOT NULL UNIQUE,
  owner_subject_id BIGINT NOT NULL,
  round_no INT NOT NULL,
  group_no TINYINT NOT NULL,
  digits CHAR(6) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  recommended_at DATETIME(6) NULL,
  purchased BOOLEAN NOT NULL DEFAULT FALSE,
  purchased_at DATETIME(6) NULL,
  created_at DATETIME(6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  UNIQUE KEY uq_pension_record_ticket (owner_subject_id, round_no, group_no, digits),
  KEY ix_pension_record_history (owner_subject_id, round_no, id),
  KEY ix_pension_record_round (round_no, id),
  CONSTRAINT fk_pension_record_0 FOREIGN KEY (owner_subject_id) REFERENCES actor_subject (id),
  CONSTRAINT fk_pension_record_1 FOREIGN KEY (round_no) REFERENCES pension_round (round_no),
  CONSTRAINT ck_pension_record_0 CHECK (group_no BETWEEN 1 AND 5),
  CONSTRAINT ck_pension_record_1 CHECK (REGEXP_LIKE(digits, '^[0-9]{6}$')),
  CONSTRAINT ck_pension_record_2 CHECK (purchased IN (0,1)),
  CONSTRAINT ck_pension_record_3 CHECK ((purchased=1 AND purchased_at IS NOT NULL) OR (purchased=0 AND purchased_at IS NULL)),
  CONSTRAINT ck_pension_record_4 CHECK (recommended_at IS NOT NULL OR purchased = 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
