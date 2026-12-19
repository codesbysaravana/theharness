package com.auth.infrastructure.db;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Creates the auth tables on a database that has none.
 *
 * The service used to assume auth_schema.sql had been applied by hand, which meant a fresh install
 * came up healthy and then refused every signup. Running the schema here is safe on an existing
 * database: the whole thing is skipped when the users table is already there.
 */
public final class SchemaBootstrap {

    private static final String SCHEMA_RESOURCE = "com/auth/infrastructure/db/schema/auth_schema.sql";

    private SchemaBootstrap() {}

    public static void applyIfEmpty() {
        try (Connection conn = NeonDatabaseConnection.getConnection()) {
            if (schemaPresent(conn)) {
                System.out.println("Auth schema present, nothing to create.");
                return;
            }
            List<String> statements = statements(readSchema());
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
            }
            System.out.println("Auth schema created: " + statements.size() + " statements.");
        } catch (Exception e) {
            // Startup must not continue on a database with no tables: every signup would 500.
            throw new IllegalStateException("Could not create the auth schema: " + e.getMessage(), e);
        }
    }

    static boolean schemaPresent(Connection conn) throws Exception {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT to_regclass('public.users') IS NOT NULL")) {
            return rs.next() && rs.getBoolean(1);
        }
    }

    static String readSchema() throws Exception {
        try (InputStream in = SchemaBootstrap.class.getClassLoader().getResourceAsStream(SCHEMA_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing on the classpath: " + SCHEMA_RESOURCE);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Splits a SQL script on semicolons, keeping dollar-quoted function bodies, quoted strings and
     * line comments intact. Splitting on ";" alone breaks on the first plpgsql function.
     */
    static List<String> statements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        String dollarTag = null;
        boolean inString = false;
        boolean inLineComment = false;

        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);

            if (inLineComment) {
                current.append(c);
                if (c == '\n') inLineComment = false;
                continue;
            }
            if (inString) {
                current.append(c);
                if (c == '\'') {
                    if (i + 1 < script.length() && script.charAt(i + 1) == '\'') {
                        current.append(script.charAt(++i));
                    } else {
                        inString = false;
                    }
                }
                continue;
            }
            if (dollarTag != null) {
                if (script.startsWith(dollarTag, i)) {
                    current.append(dollarTag);
                    i += dollarTag.length() - 1;
                    dollarTag = null;
                } else {
                    current.append(c);
                }
                continue;
            }

            if (c == '-' && i + 1 < script.length() && script.charAt(i + 1) == '-') {
                inLineComment = true;
                current.append(c);
                continue;
            }
            if (c == '\'') {
                inString = true;
                current.append(c);
                continue;
            }
            if (c == '$') {
                String tag = dollarQuoteAt(script, i);
                if (tag != null) {
                    dollarTag = tag;
                    current.append(tag);
                    i += tag.length() - 1;
                    continue;
                }
            }
            if (c == ';') {
                add(out, current);
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        add(out, current);
        return out;
    }

    /** Returns the dollar-quote tag starting at index i, such as "$$" or "$body$", or null. */
    private static String dollarQuoteAt(String script, int i) {
        int end = script.indexOf('$', i + 1);
        if (end < 0) return null;
        String tag = script.substring(i, end + 1);
        // A tag is $ + identifier + $; anything else (a parameter, a literal dollar) is not a quote.
        return tag.matches("\\$[A-Za-z_][A-Za-z0-9_]*\\$") || tag.equals("$$") ? tag : null;
    }

    private static void add(List<String> out, StringBuilder current) {
        String sql = current.toString().trim();
        if (!sql.isEmpty()) out.add(sql);
    }
}
