ALTER TABLE reservation
    DROP CONSTRAINT reservation_status_check,
    ADD COLUMN expired_at timestamptz,
    ADD CONSTRAINT reservation_lifecycle CHECK (
        (status = 'HELD' AND expired_at IS NULL) OR
        (status = 'EXPIRED' AND expired_at IS NOT NULL AND expired_at >= expires_at)
    );

CREATE INDEX reservation_due ON reservation (expires_at, id) WHERE status = 'HELD';

CREATE TABLE idempotency_record (
    operation_scope text NOT NULL,
    idempotency_key varchar(128) COLLATE "C" NOT NULL CHECK (length(btrim(idempotency_key)) > 0),
    request_fingerprint bytea NOT NULL CHECK (octet_length(request_fingerprint) = 32),
    execution_status text NOT NULL,
    http_status integer,
    response_body bytea,
    response_content_type text,
    response_location text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at timestamptz,
    PRIMARY KEY (operation_scope, idempotency_key),
    CONSTRAINT idempotency_state CHECK (
        (execution_status = 'IN_PROGRESS' AND completed_at IS NULL AND http_status IS NULL
         AND response_body IS NULL AND response_content_type IS NULL AND response_location IS NULL)
        OR
        (execution_status = 'COMPLETED' AND completed_at IS NOT NULL AND http_status IS NOT NULL
         AND http_status BETWEEN 100 AND 599 AND response_body IS NOT NULL
         AND response_content_type IS NOT NULL AND btrim(response_content_type) <> ''
         AND (http_status <> 201 OR (response_location IS NOT NULL AND btrim(response_location) <> '')))
    )
);
