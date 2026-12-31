package net.skycomposer.sgc.database.postgresql;

/**
 * Writes the parameter markers {@code ?} of a statement of the gateway protocol as PostgreSQL numbers them,
 * {@code $1}, {@code $2}, and so on, as the PostgreSQL JDBC driver does: a {@code ?} in a string, a quoted identifier,
 * a dollar-quoted string, or a comment stays, and {@code ??} is the operator {@code ?}.
 */
final class PostgresqlParameterMarkers {
    private PostgresqlParameterMarkers() {
    }

    // [impl -> dsn~database-neutral-protocol-over-websocket~1]
    static String numbered(final String sql) {
        final StringBuilder numbered = new StringBuilder(sql.length() + 8);
        int marker = 0;
        int index = 0;
        while (index < sql.length()) {
            final char current = sql.charAt(index);
            final int end;
            if (current == '\'') {
                end = quoted(sql, index, '\'', escapes(sql, index));
            } else if (current == '"') {
                end = quoted(sql, index, '"', false);
            } else if (current == '-' && sql.startsWith("--", index)) {
                end = lineEnd(sql, index);
            } else if (current == '/' && sql.startsWith("/*", index)) {
                end = commentEnd(sql, index);
            } else if (current == '$' && dollarTag(sql, index) > index) {
                end = dollarQuoted(sql, index, dollarTag(sql, index));
            } else if (current == '?' && sql.startsWith("??", index)) {
                numbered.append('?');
                index += 2;
                continue;
            } else if (current == '?') {
                numbered.append('$').append(++marker);
                ++index;
                continue;
            } else {
                end = index + 1;
            }
            numbered.append(sql, index, end);
            index = end;
        }
        return numbered.toString();
    }

    private static boolean escapes(final String sql, final int quote) {
        return quote > 0 && (sql.charAt(quote - 1) == 'E' || sql.charAt(quote - 1) == 'e')
                && (quote == 1 || !Character.isLetterOrDigit(sql.charAt(quote - 2)) && sql.charAt(quote - 2) != '_');
    }

    private static int quoted(final String sql, final int start, final char quote, final boolean backslashes) {
        int index = start + 1;
        while (index < sql.length()) {
            final char current = sql.charAt(index);
            if (backslashes && current == '\\') {
                index += 2;
            } else if (current == quote && index + 1 < sql.length() && sql.charAt(index + 1) == quote) {
                index += 2;
            } else if (current == quote) {
                return index + 1;
            } else {
                ++index;
            }
        }
        return sql.length();
    }

    private static int lineEnd(final String sql, final int start) {
        final int newline = sql.indexOf('\n', start);
        return newline < 0 ? sql.length() : newline;
    }

    private static int commentEnd(final String sql, final int start) {
        int depth = 0;
        int index = start;
        while (index < sql.length()) {
            if (sql.startsWith("/*", index)) {
                ++depth;
                index += 2;
            } else if (sql.startsWith("*/", index)) {
                index += 2;
                if (--depth == 0) {
                    return index;
                }
            } else {
                ++index;
            }
        }
        return sql.length();
    }

    /** @return the end of the dollar-quote tag that starts at {@code start}, or {@code start} when none does */
    private static int dollarTag(final String sql, final int start) {
        if (start > 0 && (Character.isLetterOrDigit(sql.charAt(start - 1)) || sql.charAt(start - 1) == '_')) {
            return start;
        }
        int index = start + 1;
        while (index < sql.length() && (Character.isLetter(sql.charAt(index)) || sql.charAt(index) == '_'
                || index > start + 1 && Character.isDigit(sql.charAt(index)))) {
            ++index;
        }
        return index < sql.length() && sql.charAt(index) == '$' ? index + 1 : start;
    }

    private static int dollarQuoted(final String sql, final int start, final int tagEnd) {
        final String tag = sql.substring(start, tagEnd);
        final int close = sql.indexOf(tag, tagEnd);
        return close < 0 ? sql.length() : close + tag.length();
    }
}
