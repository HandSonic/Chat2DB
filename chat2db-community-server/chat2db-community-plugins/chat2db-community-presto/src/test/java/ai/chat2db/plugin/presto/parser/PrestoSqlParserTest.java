package ai.chat2db.plugin.presto.parser;

import ai.chat2db.community.domain.api.model.parser.statement.Statement;
import ai.chat2db.plugin.presto.PrestoSyntaxPlugin;
import ai.chat2db.spi.ISQLParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrestoSqlParserTest {

    private final ISQLParser parser = new PrestoSyntaxPlugin().getSQLParser();

    @Test
    void keepsArrayAndMapStatementsInOrderAndAtTheirSourcePositions() {
        String array = "SELECT ARRAY[1, 2, 3]";
        String map = "SELECT MAP(ARRAY['a;b', 'c'], ARRAY[1, 2])";
        String sql = "  " + array + ";\r\n   " + map + "; SELECT 2;";
        for (List<Statement> statements : parseBoth(sql)) {
            assertEquals(List.of(array, map, "SELECT 2"), statements.stream().map(Statement::getSql).toList());
            Statement first = statements.get(0);
            assertEquals(2, first.getFirstToken().getCharPositionInLine());
            assertEquals("]", first.getLastToken().getText());
            assertEquals(2 + array.length() - 1, first.getLastToken().getStopIndex());
            assertEquals(2, statements.get(1).getFirstToken().getLine());
            assertEquals(3, statements.get(1).getFirstToken().getCharPositionInLine());
            assertEquals(sql.indexOf("SELECT 2"), statements.get(2).getFirstToken().getStartIndex());
        }
    }

    @Test
    void handlesNestedArraysSubscriptsAndCommentsWithoutChangingTheSql() {
        String sql = "SELECT ARRAY /* ] */ [ARRAY[items[COALESCE(i, 1)], data[2]],"
                + " ARRAY[3, CASE WHEN x > 0 THEN 4 ELSE 5 END]][1] FROM orders";
        for (List<Statement> statements : parseBoth(sql)) {
            assertEquals(List.of(sql), statements.stream().map(Statement::getSql).toList());
        }
        assertTrue(parser.isSelect(sql));
        assertTrue(parser.isSelect("SELECT ARRAY[]"));
    }

    @Test
    void keepsCommentsOperatorsAndSubscriptsAfterCaseEnd() {
        String sql = "SELECT ARRAY[CASE WHEN x > 0 THEN 1 ELSE 0 END /* ; ] */ * 2,\r\n"
                + " CASE WHEN x > 0 THEN ARRAY[1] ELSE ARRAY[2] END[1]] FROM orders";
        for (List<Statement> statements : parseBoth(sql + "; SELECT 2")) {
            assertEquals(List.of(sql, "SELECT 2"), statements.stream().map(Statement::getSql).toList());
            assertEquals(2, statements.get(1).getFirstToken().getLine());
            assertEquals(sql.length() + 2, statements.get(1).getFirstToken().getStartIndex());
        }
        assertTrue(parser.isSelect(sql));
    }

    @Test
    void keepsTheLastArrayBracketAtEndOfInput() {
        String sql = "SELECT ARRAY[CASE WHEN x > 0 THEN 1 ELSE 0 END]";
        for (List<Statement> statements : parseBoth(sql)) {
            assertEquals(List.of(sql), statements.stream().map(Statement::getSql).toList());
            assertEquals("]", statements.get(0).getLastToken().getText());
        }
        assertTrue(parser.isSelect(sql));
    }

    @Test
    void doesNotSplitAScalarSubqueryFromItsArrayConstructor() {
        String sql = "SELECT ARRAY[(SELECT MAX(id) FROM orders)]";
        for (List<Statement> statements : parseBoth(sql + "; SELECT 2")) {
            assertEquals(List.of(sql, "SELECT 2"), statements.stream().map(Statement::getSql).toList());
        }
    }

    @Test
    void respectsPrestoQuotesAndLiteralBackslashesAcrossStatementBoundaries() {
        String first = "SELECT ARRAY['abc\\', 'don''t;]', 'ARRAY['] AS \"a\"\";b\"";
        String second = "SELECT 'a\\'";
        String last = "SELECT 'b' AS \"a\\\"";
        for (List<Statement> statements : parseBoth(first + "; " + second + "; " + last + ";")) {
            assertEquals(List.of(first, second, last), statements.stream().map(Statement::getSql).toList());
        }
    }

    @Test
    void reportsTheSourcePositionOfAnUnmatchedBracket() {
        var errors = parser.parserStatements("SELECT 1;\r\n  SELECT ARRAY[1, 2)").getSyntaxErrors();
        assertFalse(errors.isEmpty());
        assertEquals(2, errors.get(0).getErrorStartLine());
        assertEquals(14, errors.get(0).getErrorStartPositionInLine());
        assertEquals("[", errors.get(0).getErrorTokenText());
    }

    @Test
    void neverTreatsMixedOrBrokenInputAsOneSelect() {
        assertFalse(parser.isSelect("SELECT ARRAY[1]; DELETE FROM orders"));
        assertFalse(parser.isSelect("SELECT ARRAY[1]; UNKNOWN"));
        assertFalse(parser.isSelect("SELECT ARRAY[1] # ; DELETE FROM orders"));
        assertFalse(parser.isSelect("CREATE TABLE dest AS SELECT ARRAY[1]"));
        assertFalse(parser.isSelect("SELECT ARRAY[1] INTO OUTFILE 'x'"));
        assertFalse(parser.isSelect("SELECT ARRAY[1, DELETE FROM orders]"));
        assertFalse(parser.isSelect("SELECT items[1, 2] FROM orders"));
        assertFalse(parser.isSelect("SELECT items[SELECT 1] FROM orders"));
        assertFalse(parser.isSelect("SELECT [1]"));
        assertFalse(parser.isSelect("SELECT 'a\\'; UPDATE orders SET name = 'b'"));
        assertFalse(parser.isSelect("SELECT ARRAY[1, 2)"));
        assertFalse(parser.isSelect("SELECT ARRAY[1, 2"));
        assertFalse(parser.isSelect("CALL system.runtime.kill_query('id', 'why')"));
    }

    private List<List<Statement>> parseBoth(String sql) {
        var full = parser.parserStatements(sql);
        assertTrue(full.getSyntaxErrors().isEmpty(), full.getSyntaxErrors().toString());
        return List.of(full.getStatements(), parser.simpleParserStatements(sql).getStatements());
    }
}
