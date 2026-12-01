package dev.learning.limiter;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import dev.learning.limiter.RateLimitAlgorithm.Event;
import dev.learning.limiter.RateLimitAlgorithm.State;

@Repository
public class RateLimitRepository {
    private final JdbcTemplate jdbc;

    public RateLimitRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public State lock(String clientId, AlgorithmType type) {
        long initial = type == AlgorithmType.TOKEN_BUCKET ? RateLimitAlgorithm.LIMIT * RateLimitAlgorithm.MICROS : 0;
        jdbc.update("""
                INSERT INTO rate_limit_state(client_id, algorithm, balance, updated_at)
                VALUES (?, ?, ?, floor(extract(epoch from clock_timestamp()) * 1000)::bigint)
                ON CONFLICT (client_id, algorithm) DO NOTHING
                """, clientId, type.name(), initial);
        return jdbc.queryForObject("""
                SELECT * FROM rate_limit_state WHERE client_id = ? AND algorithm = ? FOR UPDATE
                """, (rs, row) -> new State(rs.getLong("balance"), rs.getLong("current_count"),
                rs.getLong("previous_count"), rs.getLong("window_start"), rs.getLong("updated_at")), clientId, type.name());
    }

    public long databaseTime() {
        return jdbc.queryForObject("SELECT floor(extract(epoch from clock_timestamp()) * 1000)::bigint", Long.class);
    }

    public List<Event> activeEvents(String clientId, long now) {
        jdbc.update("DELETE FROM rate_limit_event WHERE client_id = ? AND occurred_at <= ?",
                clientId, now - RateLimitAlgorithm.WINDOW_MS);
        return jdbc.query("""
                SELECT occurred_at, cost FROM rate_limit_event WHERE client_id = ? ORDER BY occurred_at, id
                """, (rs, row) -> new Event(rs.getLong("occurred_at"), rs.getInt("cost")), clientId);
    }

    public void appendEvent(String clientId, int cost, long now) {
        jdbc.update("INSERT INTO rate_limit_event(client_id, cost, occurred_at) VALUES (?, ?, ?)", clientId, cost, now);
    }

    public void save(String clientId, AlgorithmType type, State state) {
        jdbc.update("""
                UPDATE rate_limit_state SET balance = ?, current_count = ?, previous_count = ?,
                window_start = ?, updated_at = ? WHERE client_id = ? AND algorithm = ?
                """, state.balance(), state.current(), state.previous(), state.windowStart(), state.updatedAt(),
                clientId, type.name());
    }
}
