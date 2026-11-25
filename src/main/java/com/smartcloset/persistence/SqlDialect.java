package com.smartcloset.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.LinkedCaseInsensitiveMap;

/**
 * The few statements that H2 and PostgreSQL spell differently (docs/design/2026-11-24-PostgreSQL支持与数据迁移设计.md 3.3).
 * On H2 every method returns exactly the SQL the callers used before, so the H2 behaviour never changes; everything
 * else is written once in SQL both databases run.
 */
public final class SqlDialect {
    public enum Vendor { H2, POSTGRESQL }

    public static final SqlDialect H2 = new SqlDialect(Vendor.H2);
    public static final SqlDialect POSTGRESQL = new SqlDialect(Vendor.POSTGRESQL);

    /** The Flyway location of the application's migrations; {vendor} is h2 or postgresql. */
    public static final String LOCATION = "classpath:db/migration/{vendor}";

    private static final Map<DataSource, SqlDialect> KNOWN = Collections.synchronizedMap(new WeakHashMap<>());

    private final Vendor vendor;

    private SqlDialect(Vendor vendor) { this.vendor = vendor; }

    public Vendor vendor() { return vendor; }

    public boolean postgres() { return vendor == Vendor.POSTGRESQL; }

    /** Flyway folder name: db/migration/{vendor}. */
    public String folder() { return vendor == Vendor.H2 ? "h2" : "postgresql"; }

    /** Replaces the {vendor} placeholder of a Flyway location such as classpath:db/migration/{vendor}. */
    public String location(String template) { return template.replace("{vendor}", folder()); }

    /** The dialect of a data source, read once from its metadata (inside a transaction, from the bound connection). */
    public static SqlDialect of(DataSource source) {
        var known = KNOWN.get(source);
        if (known != null) return known;
        Connection connection = DataSourceUtils.getConnection(source);
        try {
            var dialect = of(connection);
            KNOWN.put(source, dialect);
            return dialect;
        } finally {
            DataSourceUtils.releaseConnection(connection, source);
        }
    }

    public static SqlDialect of(JdbcTemplate db) { return of(db.getDataSource()); }

    public static SqlDialect of(Connection connection) {
        try {
            return forProduct(connection.getMetaData().getDatabaseProductName());
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("Cannot read the database product name", e);
        }
    }

    public static SqlDialect forProduct(String product) {
        if ("H2".equalsIgnoreCase(product)) return H2;
        if ("PostgreSQL".equalsIgnoreCase(product)) return POSTGRESQL;
        throw new IllegalStateException("Unsupported database: " + product + " (only H2 and PostgreSQL)");
    }

    /** JDBC URL shortcut for tools that have not opened a connection yet. */
    public static SqlDialect forUrl(String url) {
        if (url.startsWith("jdbc:h2:")) return H2;
        if (url.startsWith("jdbc:postgresql:")) return POSTGRESQL;
        throw new IllegalStateException("Unsupported database URL (only jdbc:h2: and jdbc:postgresql:)");
    }

    /**
     * Insert-or-update by key with one "?" per column. H2: {@code MERGE INTO t(cols) KEY(keys) VALUES(?,…)};
     * PostgreSQL: {@code INSERT … ON CONFLICT (keys) DO UPDATE SET c=EXCLUDED.c} for every non-key column. As with
     * H2's MERGE, columns not named keep their stored value when the row exists. keys must be the primary key or a
     * unique constraint.
     */
    public String upsert(String table, String keys, String columns) {
        return upsert(table, keys, columns, String.join(",", Collections.nCopies(split(columns).length, "?")));
    }

    /** As {@link #upsert(String, String, String)} with explicit value expressions (placeholders or literals). */
    public String upsert(String table, String keys, String columns, String values) {
        if (vendor == Vendor.H2) return "MERGE INTO " + table + "(" + columns + ") KEY(" + keys + ") VALUES(" + values + ")";
        var keySet = Arrays.stream(split(keys)).map(String::toLowerCase).collect(Collectors.toSet());
        var updates = Arrays.stream(split(columns)).filter(c -> !keySet.contains(c.toLowerCase())).map(c -> c + "=EXCLUDED." + c).toList();
        return "INSERT INTO " + table + "(" + columns + ") VALUES(" + values + ") ON CONFLICT (" + keys + ") DO "
                + (updates.isEmpty() ? "NOTHING" : "UPDATE SET " + String.join(",", updates));
    }

    /**
     * Runs a statement whose constraint violation (usually a duplicate key) the caller catches and then carries on.
     * PostgreSQL aborts the whole transaction on any error, so there the statement runs inside a savepoint that is
     * rolled back on failure and the exception is rethrown unchanged; on H2, or outside a transaction, it runs as is.
     */
    public <T> T guarded(DataSource source, Supplier<T> statement) {
        if (vendor == Vendor.H2 || !TransactionSynchronizationManager.isActualTransactionActive()) return statement.get();
        Connection connection = DataSourceUtils.getConnection(source);
        try {
            Savepoint savepoint = connection.setSavepoint();
            T result;
            try {
                result = statement.get();
            } catch (RuntimeException e) {
                connection.rollback(savepoint);
                throw e;
            }
            connection.releaseSavepoint(savepoint);
            return result;
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("Savepoint failed", e);
        } finally {
            DataSourceUtils.releaseConnection(connection, source);
        }
    }

    public <T> T guarded(JdbcTemplate db, Supplier<T> statement) { return guarded(db.getDataSource(), statement); }

    /** {@link #guarded(DataSource, Supplier)} for an update; returns the affected row count. */
    public int guardedUpdate(JdbcTemplate db, String sql, Object... args) { return guarded(db, () -> db.update(sql, args)); }

    /**
     * Rows of queryForList that leave the server as they are (JSON, assistant tool output) keep H2's upper-case column
     * labels on PostgreSQL too, which folds unquoted labels to lower case. On H2 the rows come back unchanged.
     */
    public static List<Map<String, Object>> upperKeys(List<Map<String, Object>> rows) {
        boolean upper = rows.stream().allMatch(r -> r.keySet().stream().allMatch(k -> k.equals(k.toUpperCase(Locale.ROOT))));
        if (upper) return rows;
        var out = new ArrayList<Map<String, Object>>(rows.size());
        for (var row : rows) {
            var copy = new LinkedCaseInsensitiveMap<Object>(row.size(), Locale.ROOT);
            row.forEach((k, v) -> copy.put(k.toUpperCase(Locale.ROOT), v));
            out.add(copy);
        }
        return out;
    }

    private static String[] split(String list) {
        return Arrays.stream(list.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    @Override
    public String toString() { return vendor.name(); }
}
