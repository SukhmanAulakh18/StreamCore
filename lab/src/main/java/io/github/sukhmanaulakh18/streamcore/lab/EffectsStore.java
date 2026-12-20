package io.github.sukhmanaulakh18.streamcore.lab;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** The run's effects table in PostgreSQL. The runner reads it; the order processor writes it. */
final class EffectsStore implements AutoCloseable {
    static final String BASELINE_PREFIX = "b-";

    private final String table;
    private final Connection connection;

    EffectsStore(Target target, String table) {
        if (!table.matches("lab_effects_[0-9a-f]{32}")) {
            throw new IllegalArgumentException("Invalid effects table name");
        }
        this.table = table;
        try {
            Properties p = new Properties();
            p.setProperty("user", target.jdbcUser());
            p.setProperty("password", target.jdbcPassword());
            this.connection = DriverManager.getConnection(target.jdbcUrl(), p);
        } catch (SQLException e) {
            throw new LabException("Cannot connect to the effects database: " + e.getMessage(), e);
        }
    }

    String table() {
        return table;
    }

    /** Creates the table. The correct consumer relies on the unique key; the not_idempotent variant has none. */
    void create(boolean withUniqueKey) {
        String unique = withUniqueKey ? ", unique (experiment_id, event_key, seq)" : "";
        exec("create table " + table + " (id bigserial primary key, experiment_id text not null,"
                + " event_key text not null, seq bigint not null, checksum text not null,"
                + " kafka_partition int not null, kafka_offset bigint not null, price double precision,"
                + " produced_at_ms bigint not null, processed_at_ms bigint not null" + unique + ")");
        exec("comment on table " + table + " is 'streamcore-lab created=" + Instant.now() + "'");
    }

    void drop() {
        exec("drop table if exists " + table);
    }

    long countDistinct(boolean baseline) {
        String cond = baseline ? "like" : "not like";
        return queryLong("select count(*) from (select distinct event_key, seq from " + table + " where event_key "
                + cond + " '" + BASELINE_PREFIX + "%') t");
    }

    List<Effect> read(boolean baseline) {
        String cond = baseline ? "like" : "not like";
        List<Effect> out = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("select id, event_key, seq, checksum, kafka_partition,"
                + " kafka_offset, produced_at_ms, processed_at_ms from " + table + " where event_key " + cond
                + " '" + BASELINE_PREFIX + "%' order by id")) {
            ps.setFetchSize(10_000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Effect(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4), rs.getInt(5),
                            rs.getLong(6), rs.getLong(7), rs.getLong(8)));
                }
            }
        } catch (SQLException e) {
            throw new LabException("Cannot read effects: " + e.getMessage(), e);
        }
        return out;
    }

    String serverVersion() {
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery("select version()")) {
            return rs.next() ? rs.getString(1) : "unknown";
        } catch (SQLException e) {
            return "unknown";
        }
    }

    private long queryLong(String sql) {
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new LabException("Cannot query effects: " + e.getMessage(), e);
        }
    }

    private void exec(String sql) {
        try (Statement st = connection.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            throw new LabException("Database statement failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException ignored) {
            // best effort
        }
    }
}
