package com.account0.common;

/** Small SQL fragments for PostgreSQL over this schema's TEXT dates ('YYYY-MM-DD'). */
public final class Sql {
    private Sql() {}

    /**
     * {@code textDate + days} as 'YYYY-MM-DD' text; NULL when the input is NULL or not a 'YYYY-MM-DD' string
     * (what SQLite's {@code date(x, '+N days')} returned before P15).
     */
    public static String datePlusDays(String textDateExpr, int days) {
        return "(CASE WHEN " + textDateExpr + " ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$' THEN to_char(to_date(" + textDateExpr
                + ", 'YYYY-MM-DD') + " + days + ", 'YYYY-MM-DD') END)";
    }
}
