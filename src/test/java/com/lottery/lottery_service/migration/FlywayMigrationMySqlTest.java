package com.lottery.lottery_service.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lottery.lottery_service.support.MySqlContainerSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 제품 migration({@code db/migration})이 빈 MySQL 8.4에 적용되고 설계 스키마와 같은지 확인한다. */
class FlywayMigrationMySqlTest extends MySqlContainerSupport {

  private static final Path SCHEMA = Path.of("docs/contracts/schema.sql");
  private static final Path V1 =
      Path.of("src/main/resources/db/migration/V1__first_release_schema.sql");

  @Test
  @DisplayName("설계 스키마 파일로 만든 DB와 모든 migration으로 만든 DB는 테이블·컬럼·인덱스·제약이 같다(C-36)")
  void schemaFileMatchesMigrations() throws Exception {
    String fromFile = "schema_from_file";
    String fromMigrations = "schema_from_migrations";
    recreateDatabase(fromFile);
    recreateDatabase(fromMigrations);
    try (Connection c = openConnection(fromFile);
        Statement st = c.createStatement()) {
      for (String statement : statements(Files.readString(SCHEMA))) {
        st.execute(statement);
      }
    }
    flyway(fromMigrations).migrate();

    for (String query : STRUCTURE) {
      assertThat(structure(fromMigrations, query)).as(query).isEqualTo(structure(fromFile, query));
    }
    assertThat(structure(fromFile, STRUCTURE.get(0))).isNotEmpty();
  }

  @Test
  @DisplayName("V1 migration은 고정한다. 첫 출시 설계 스키마의 테이블만 만들고 개인 사용 릴리스 뒤 테이블은 V2부터다")
  void v1IsFrozen() throws Exception {
    String v1 = Files.readString(V1);
    assertThat(countCreateTables(v1)).isEqualTo(26 + 2);
    assertThat(v1).doesNotContain("personal_notification");
  }

  @Test
  @DisplayName("빈 DB에 migration을 적용하면 설계 스키마와 V2(개인 알림)·V3(연금복권)의 테이블이 모두 생기고, 다시 적용해도 바뀌지 않는다")
  void migratesEmptyDatabase() throws Exception {
    String db = "flyway_empty";
    recreateDatabase(db);
    Flyway flyway = flyway(db);

    MigrateResult first = flyway.migrate();
    assertThat(first.success).isTrue();
    assertThat(first.migrationsExecuted).isEqualTo(3);
    assertThat(first.targetSchemaVersion).isEqualTo("3");

    long expectedTables = countCreateTables(Files.readString(SCHEMA));
    assertThat(countTables(db, "flyway_schema_history"))
        .isEqualTo(expectedTables)
        .isEqualTo(26 + 2 + 1 + 3);

    MigrateResult second = flyway.migrate();
    assertThat(second.migrationsExecuted).isZero();
    flyway.validate();
  }

  @Test
  @DisplayName("옛 테이블이 남은 DB에는 migration을 적용하지 않는다")
  void refusesNonEmptyDatabaseWithoutHistory() throws Exception {
    String db = "flyway_leftover";
    recreateDatabase(db);
    try (Connection c = openConnection(db);
        Statement st = c.createStatement()) {
      st.execute("CREATE TABLE lotto_record (id BIGINT PRIMARY KEY, numbers VARCHAR(64))");
    }

    assertThatThrownBy(() -> flyway(db).migrate())
        .isInstanceOf(FlywayException.class)
        .hasMessageContaining("non-empty schema");
    assertThat(countTables(db, "")).isEqualTo(1);
  }

  private static Flyway flyway(String db) {
    return Flyway.configure()
        .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
        .schemas(db)
        .createSchemas(false)
        .locations("classpath:db/migration")
        .load();
  }

  private static long countTables(String db, String excluded) throws Exception {
    try (Connection c = openConnection(null);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.tables"
                    + " WHERE table_schema = ? AND table_name <> ?")) {
      ps.setString(1, db);
      ps.setString(2, excluded);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /** 비교할 구조. flyway_schema_history는 뺀다. */
  private static final List<String> STRUCTURE =
      List.of(
          "SELECT table_name, column_name, ordinal_position, column_type, is_nullable,"
              + " column_default, extra, character_set_name, collation_name"
              + " FROM information_schema.columns WHERE table_schema = ?"
              + " AND table_name <> 'flyway_schema_history' ORDER BY table_name, ordinal_position",
          "SELECT table_name, index_name, seq_in_index, column_name, non_unique"
              + " FROM information_schema.statistics WHERE table_schema = ?"
              + " AND table_name <> 'flyway_schema_history' ORDER BY table_name, index_name, seq_in_index",
          "SELECT table_name, constraint_name, constraint_type"
              + " FROM information_schema.table_constraints WHERE table_schema = ?"
              + " AND table_name <> 'flyway_schema_history' ORDER BY table_name, constraint_name",
          "SELECT constraint_name, check_clause FROM information_schema.check_constraints"
              + " WHERE constraint_schema = ? ORDER BY constraint_name",
          "SELECT table_name, constraint_name, column_name, referenced_table_name,"
              + " referenced_column_name, ordinal_position FROM information_schema.key_column_usage"
              + " WHERE table_schema = ? AND referenced_table_name IS NOT NULL"
              + " ORDER BY table_name, constraint_name, ordinal_position");

  private static List<String> structure(String db, String query) throws SQLException {
    List<String> rows = new java.util.ArrayList<>();
    try (Connection c = openConnection(null);
        PreparedStatement ps = c.prepareStatement(query)) {
      ps.setString(1, db);
      try (ResultSet rs = ps.executeQuery()) {
        int columns = rs.getMetaData().getColumnCount();
        while (rs.next()) {
          StringBuilder row = new StringBuilder();
          for (int i = 1; i <= columns; i++) {
            row.append(rs.getString(i)).append('|');
          }
          rows.add(row.toString());
        }
      }
    }
    return rows;
  }

  /** 줄 끝의 세미콜론으로 문장을 나누고 주석 줄을 뺀다. */
  private static List<String> statements(String sql) {
    List<String> out = new java.util.ArrayList<>();
    StringBuilder current = new StringBuilder();
    for (String line : sql.lines().toList()) {
      if (line.isBlank() || line.stripLeading().startsWith("--")) {
        continue;
      }
      current.append(line).append('\n');
      if (line.stripTrailing().endsWith(";")) {
        out.add(current.toString().trim().replaceAll(";$", ""));
        current.setLength(0);
      }
    }
    return out;
  }

  private static long countCreateTables(String sql) {
    return sql.lines().filter(l -> l.startsWith("CREATE TABLE ")).count();
  }
}
