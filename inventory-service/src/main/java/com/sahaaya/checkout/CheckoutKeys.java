package com.sahaaya.checkout;

import java.util.Arrays;
import java.util.UUID;
import com.sahaaya.idempotency.StoredResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class CheckoutKeys {
    public record Result(UUID orderId, StoredResponse response) {}
    private final JdbcTemplate jdbc;
    private final CheckoutResponses responses;

    public CheckoutKeys(JdbcTemplate jdbc, CheckoutResponses responses) {
        this.jdbc = jdbc;
        this.responses = responses;
    }

    boolean claim(String key, byte[] digest, UUID proposedId) {
        return jdbc.update("""
                INSERT INTO idempotency_record(operation_scope,idempotency_key,request_fingerprint,execution_status,saga_id)
                VALUES ('CHECKOUT',?,?,'IN_PROGRESS',?) ON CONFLICT (operation_scope,idempotency_key) DO NOTHING
                """, key, digest, proposedId) == 1;
    }

    public Result lookup(String key, byte[] digest) {
        return jdbc.queryForObject("""
                SELECT * FROM idempotency_record WHERE operation_scope='CHECKOUT' AND idempotency_key=?
                """, (rs, n) -> {
            if (!Arrays.equals(digest, rs.getBytes("request_fingerprint"))) {
                return new Result(null, responses.error(409, "IDEMPOTENCY_KEY_CONFLICT"));
            }
            var id = rs.getObject("saga_id", UUID.class);
            if ("IN_PROGRESS".equals(rs.getString("execution_status"))) return new Result(id, null);
            return new Result(id, new StoredResponse(rs.getInt("http_status"), rs.getBytes("response_body"),
                    rs.getString("response_content_type"), rs.getString("response_location")));
        }, key);
    }

    public String lockOwner(UUID saga) {
        return jdbc.queryForObject("""
                SELECT idempotency_key FROM idempotency_record
                WHERE operation_scope='CHECKOUT' AND saga_id=? FOR UPDATE
                """, String.class, saga);
    }

    public void complete(String key, UUID saga, StoredResponse result) {
        int changed = jdbc.update("""
                UPDATE idempotency_record SET execution_status='COMPLETED', completed_at=clock_timestamp(),
                    saga_id=?, http_status=?, response_body=?, response_content_type=?, response_location=?
                WHERE operation_scope='CHECKOUT' AND idempotency_key=? AND execution_status='IN_PROGRESS'
                """, saga, result.status(), result.body(), result.contentType(), result.location(), key);
        if (changed != 1) throw new IllegalStateException("Checkout completion lost its owner");
    }
}
