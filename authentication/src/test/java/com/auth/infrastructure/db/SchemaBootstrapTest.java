package com.auth.infrastructure.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The schema the service applies to an empty database has to split into whole statements.
 *
 * It lives in this package because the splitter it exercises is package-private: the test in
 * com.auth.test could not see statements() or readSchema() and the whole auth job failed to compile.
 */
class SchemaBootstrapTest {

    @Test
    void theShippedSchemaSplitsIntoWholeStatements() throws Exception {
        List<String> statements = SchemaBootstrap.statements(SchemaBootstrap.readSchema());

        assertTrue(statements.size() >= 6, "expected the schema to have several statements");
        for (String sql : statements) {
            assertFalse(sql.isBlank());
            // Every statement keeps its own dollar-quoted body and its own string literals.
            assertEquals(count(sql, "$$") % 2, 0, "unbalanced dollar quoting in: " + sql);
            assertEquals(count(sql, "'") % 2, 0, "unbalanced quotes in: " + sql);
        }
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE users")));
        // The trigger function is one statement, not a fragment of one.
        assertTrue(statements.stream().anyMatch(s -> s.contains("FUNCTION update_updated_at_column")
                && s.contains("BEGIN") && s.contains("RETURN NEW")));
    }

    @Test
    void aCommentOrStringWithASemicolonDoesNotSplit() {
        List<String> statements = SchemaBootstrap.statements(
                "SELECT 1; -- a;comment\nSELECT 'a;b'; SELECT \"x\";");

        assertEquals(3, statements.size());
        assertEquals("SELECT 1", statements.get(0));
        assertTrue(statements.get(1).contains("'a;b'"));
    }

    @Test
    void aDollarQuotedBodyKeepsItsSemicolons() {
        List<String> statements = SchemaBootstrap.statements(
                "CREATE FUNCTION f() RETURNS int AS $body$ BEGIN; RETURN 1; END; $body$ LANGUAGE plpgsql;\nSELECT 2;");

        assertEquals(2, statements.size());
        assertTrue(statements.get(0).contains("END; $body$"));
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }
}
