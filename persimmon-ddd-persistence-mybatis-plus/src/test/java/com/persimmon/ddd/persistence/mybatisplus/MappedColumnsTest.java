package com.persimmon.ddd.persistence.mybatisplus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.persimmon.ddd.application.DomainEvents;
import com.persimmon.ddd.application.DuplicateEntityException;
import com.persimmon.ddd.core.AbstractAggregateRoot;
import com.persimmon.ddd.core.Identifier;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.EnumOrdinalTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** What the row says of a column with {@code @TableField} holds on an update as it does on the insert. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:documents;DB_CLOSE_DELAY=-1")
class MappedColumnsTest {
  static final Instant CREATED = Instant.parse("2026-12-01T08:00:00Z");
  static final Instant UPDATED = Instant.parse("2026-12-02T09:30:00Z");

  record DocumentId(String value) implements Identifier {}

  enum Status { DRAFT, FINAL }

  static final class Document extends AbstractAggregateRoot<DocumentId> {
    private final DocumentId id;
    String code;
    Status status;
    List<String> tags;
    List<String> skus = List.of();

    Document(String id, String code, long version) {
      this.id = new DocumentId(id);
      this.code = code;
      restoreVersion(version);
    }

    @Override
    public DocumentId id() {
      return id;
    }
  }

  /** A list kept as text, as a JSON column's handler does it. */
  public static class TagsHandler extends BaseTypeHandler<List<String>> {
    @Override
    public void setNonNullParameter(PreparedStatement statement, int i, List<String> tags, JdbcType type) throws SQLException {
      statement.setString(i, String.join(",", tags));
    }

    @Override
    public List<String> getNullableResult(ResultSet rows, String column) throws SQLException {
      return parse(rows.getString(column));
    }

    @Override
    public List<String> getNullableResult(ResultSet rows, int column) throws SQLException {
      return parse(rows.getString(column));
    }

    @Override
    public List<String> getNullableResult(CallableStatement call, int column) throws SQLException {
      return parse(call.getString(column));
    }

    private static List<String> parse(String tags) {
      return tags == null ? null : List.of(tags.split(","));
    }
  }

  /** {@code toRow} fills the aggregate's own columns only; the others are the database's, the handler's or an import's. */
  @TableName("document")
  public static class DocumentRow {
    @TableId public String id;
    public String code;
    @TableField(typeHandler = TagsHandler.class) public List<String> tags;
    @TableField(typeHandler = EnumOrdinalTypeHandler.class) public Status status;
    @TableField(updateStrategy = FieldStrategy.NEVER) public String source;
    @TableField(update = "%s + 1") public Integer edits;
    @TableField(fill = FieldFill.INSERT) public Instant createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE) public Instant updatedAt;
    @Version public Long version;
  }

  @Mapper
  interface DocumentMapper extends BaseMapper<DocumentRow> {}

  static final class Documents extends MybatisPlusAggregateRepository<Document, DocumentRow> {
    private final JdbcTemplate jdbc;

    Documents(DocumentMapper mapper, DomainEvents events, JdbcTemplate jdbc) {
      super(mapper, events);
      this.jdbc = jdbc;
    }

    void save(Document document) {
      saveAggregate(document);
    }

    @Override
    protected DocumentRow toRow(Document document) {
      DocumentRow row = new DocumentRow();
      row.id = document.id().value();
      row.code = document.code;
      row.tags = document.tags;
      row.status = document.status;
      row.edits = 0;
      return row;
    }

    @Override
    protected void saveChildren(Document document) {
      jdbc.update("DELETE FROM document_line WHERE document = ?", document.id().value());
      document.skus.forEach(sku -> jdbc.update("INSERT INTO document_line (document, sku) VALUES (?, ?)", document.id().value(), sku));
    }
  }

  @SpringBootConfiguration
  @EnableAutoConfiguration
  static class App {
    Instant now;

    @Bean
    DomainEvents domainEvents() {
      return event -> {};
    }

    @Bean
    Documents documents(DocumentMapper mapper, DomainEvents events, JdbcTemplate jdbc) {
      return new Documents(mapper, events, jdbc);
    }

    @Bean
    MetaObjectHandler auditColumns() {
      return new MetaObjectHandler() {
        @Override
        public void insertFill(MetaObject row) {
          strictInsertFill(row, "createdAt", Instant.class, now);
          strictInsertFill(row, "updatedAt", Instant.class, now);
        }

        @Override
        public void updateFill(MetaObject row) {
          strictUpdateFill(row, "updatedAt", Instant.class, now);
        }
      };
    }
  }

  @Autowired Documents documents;
  @Autowired DocumentMapper mapper;
  @Autowired App app;
  @Autowired TransactionTemplate tx;
  @Autowired JdbcTemplate jdbc;

  @BeforeEach
  void clean() {
    jdbc.update("DELETE FROM document_line");
    jdbc.update("DELETE FROM document");
    app.now = CREATED;
  }

  private void save(Document document) {
    tx.executeWithoutResult(s -> documents.save(document));
  }

  private <T> T column(String name, Class<T> type) {
    return jdbc.queryForObject("SELECT " + name + " FROM document WHERE id = 'd-1'", type);
  }

  @Test
  void aColumnWithATypeHandlerIsUpdatedThroughIt() {
    Document document = new Document("d-1", "A", 0);
    document.tags = List.of("red", "blue");
    save(document);
    assertEquals("red,blue", column("tags", String.class));

    document.tags = List.of("red", "green");
    save(document);
    assertEquals("red,green", column("tags", String.class));

    document.tags = null;
    save(document);
    assertNull(column("tags", String.class), "the aggregate cleared it");
  }

  @Test
  void aTypeHandlerThatNeedsThePropertysTypeIsToldItOnUpdateToo() {
    Document document = new Document("d-1", "A", 0);
    document.status = Status.DRAFT;
    save(document);
    assertEquals(0, column("status", Integer.class));

    document.status = Status.FINAL;
    save(document);
    assertEquals(1, column("status", Integer.class));
  }

  @Test
  void aColumnTheRowNeverUpdatesKeepsItsValue() {
    save(new Document("d-1", "A", 0));
    jdbc.update("UPDATE document SET source = 'import'");

    save(new Document("d-1", "B", 1));
    assertEquals("B", column("code", String.class));
    assertEquals("import", column("source", String.class));
  }

  @Test
  void aFilledColumnIsFilledOnUpdateAndOneFilledOnInsertAloneIsKept() {
    save(new Document("d-1", "A", 0));
    app.now = UPDATED;

    save(new Document("d-1", "B", 1));
    DocumentRow row = mapper.selectById("d-1");
    assertEquals(CREATED, row.createdAt);
    assertEquals(UPDATED, row.updatedAt);
  }

  @Test
  void aColumnWithAnUpdateExpressionIsWrittenByIt() {
    save(new Document("d-1", "A", 0));
    save(new Document("d-1", "B", 1));
    save(new Document("d-1", "C", 2));
    assertEquals(2, column("edits", Integer.class));
  }

  @Test
  void aUniqueValueAnotherRowHoldsIsADuplicateOnUpdateToo() {
    save(new Document("d-1", "A", 0));
    save(new Document("d-2", "B", 0));

    DuplicateEntityException refused = assertThrows(DuplicateEntityException.class, () -> save(new Document("d-1", "B", 1)));
    assertInstanceOf(DuplicateKeyException.class, refused.getCause());
    assertEquals("A", column("code", String.class));
  }

  @Test
  void aUniqueValueAnotherAggregatesChildHoldsIsADuplicateToo() {
    Document first = new Document("d-1", "A", 0);
    first.skus = List.of("sku-1");
    save(first);
    Document second = new Document("d-2", "B", 0);
    second.skus = List.of("sku-1");
    assertThrows(DuplicateEntityException.class, () -> save(second));
  }
}
