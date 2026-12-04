package com.sahaaya.idempotency;

import java.util.Arrays;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class IdempotencyRepository {
    private final JdbcTemplate jdbc;

    public IdempotencyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean claim(String key, byte[] fingerprint) {
        return jdbc.update("""
                INSERT INTO idempotency_record(operation_scope, idempotency_key, request_fingerprint, execution_status)
                VALUES ('CREATE_RESERVATION', ?, ?, 'IN_PROGRESS')
                ON CONFLICT (operation_scope, idempotency_key) DO NOTHING
                """, key, fingerprint) == 1;
    }

    // At READ COMMITTED this second statement sees the transaction that won the unique-key race.
    public Optional<StoredResponse> replay(String key, byte[] fingerprint) {
        return jdbc.queryForObject("""
                SELECT request_fingerprint, http_status, response_body, response_content_type, response_location
                FROM idempotency_record WHERE operation_scope = 'CREATE_RESERVATION' AND idempotency_key = ?
                AND execution_status = 'COMPLETED'
                """, (row, n) -> Arrays.equals(row.getBytes("request_fingerprint"), fingerprint)
                ? Optional.of(new StoredResponse(row.getInt("http_status"), row.getBytes("response_body"),
                        row.getString("response_content_type"), row.getString("response_location")))
                : Optional.empty(), key);
    }

    public void complete(String key, StoredResponse result) {
        int changed = jdbc.update("""
                UPDATE idempotency_record SET execution_status = 'COMPLETED', http_status = ?, response_body = ?,
                    response_content_type = ?, response_location = ?, completed_at = clock_timestamp()
                WHERE operation_scope = 'CREATE_RESERVATION' AND idempotency_key = ? AND execution_status = 'IN_PROGRESS'
                """, result.status(), result.body(), result.contentType(), result.location(), key);
        if (changed != 1) {
            throw new IllegalStateException("Lost idempotency claim");
        }
    }
}
