ALTER TABLE sku ADD COLUMN price_minor_units bigint NOT NULL DEFAULT 100 CHECK (price_minor_units > 0);

ALTER TABLE reservation DROP CONSTRAINT reservation_lifecycle,
    ADD CONSTRAINT reservation_lifecycle CHECK (
        (status IN ('HELD','CHECKOUT_IN_PROGRESS','CONFIRMED','RELEASED') AND expired_at IS NULL)
        OR (status = 'EXPIRED' AND expired_at IS NOT NULL AND expired_at >= expires_at)
    );

CREATE TABLE customer_order (
    id uuid PRIMARY KEY,
    reservation_id uuid NOT NULL UNIQUE REFERENCES reservation,
    status text NOT NULL CHECK (status IN ('PENDING','CONFIRMED','PAYMENT_DECLINED','COMPENSATED')),
    total_amount_minor_units bigint NOT NULL CHECK (total_amount_minor_units > 0),
    currency text NOT NULL CHECK (currency = 'INR'),
    latitude numeric(9,6) NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude numeric(9,6) NOT NULL CHECK (longitude BETWEEN -180 AND 180),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (id, reservation_id)
);

-- A shared order/saga ID gives the durable payment intent exactly one owner.
CREATE TABLE checkout_saga (
    id uuid PRIMARY KEY,
    reservation_id uuid NOT NULL UNIQUE,
    FOREIGN KEY (id, reservation_id) REFERENCES customer_order (id, reservation_id),
    state text NOT NULL CHECK (state IN ('PAYMENT_PENDING','PAYMENT_UNKNOWN','PAYMENT_PAID','REFUND_PENDING',
        'REFUND_UNKNOWN','CONFIRMED','PAYMENT_DECLINED','COMPENSATED')),
    price_by_sku jsonb NOT NULL CHECK (jsonb_typeof(price_by_sku) = 'object'),
    charge_key uuid NOT NULL UNIQUE,
    refund_key uuid NOT NULL UNIQUE CHECK (refund_key <> charge_key),
    charge_reference text,
    refund_reference text,
    payment_status text GENERATED ALWAYS AS (CASE state
        WHEN 'PAYMENT_PENDING' THEN 'PENDING' WHEN 'PAYMENT_UNKNOWN' THEN 'UNKNOWN'
        WHEN 'PAYMENT_DECLINED' THEN 'DECLINED' WHEN 'REFUND_PENDING' THEN 'REFUND_PENDING'
        WHEN 'REFUND_UNKNOWN' THEN 'REFUND_UNKNOWN' WHEN 'COMPENSATED' THEN 'REFUNDED'
        ELSE 'PAID' END) STORED,
    retry_count integer NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    last_error text,
    lease_owner uuid,
    lease_until timestamptz,
    fence bigint NOT NULL DEFAULT 0 CHECK (fence >= 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK ((lease_owner IS NULL) = (lease_until IS NULL)),
    CHECK ((charge_reference IS NULL) = (state IN ('PAYMENT_PENDING','PAYMENT_UNKNOWN'))),
    CHECK ((refund_reference IS NOT NULL) = (state = 'COMPENSATED'))
);
CREATE INDEX checkout_due ON checkout_saga (next_attempt_at,id)
    WHERE state IN ('PAYMENT_PENDING','PAYMENT_UNKNOWN','PAYMENT_PAID','REFUND_PENDING','REFUND_UNKNOWN');

CREATE TABLE order_line (
    order_id uuid NOT NULL REFERENCES customer_order,
    sku_id bigint NOT NULL,
    node_id bigint NOT NULL,
    quantity integer NOT NULL CHECK (quantity > 0),
    unit_price_minor_units bigint NOT NULL CHECK (unit_price_minor_units > 0),
    PRIMARY KEY (order_id, sku_id, node_id),
    FOREIGN KEY (sku_id, node_id) REFERENCES inventory
);

ALTER TABLE idempotency_record ADD COLUMN saga_id uuid UNIQUE REFERENCES checkout_saga DEFERRABLE INITIALLY DEFERRED,
    ADD CONSTRAINT checkout_claim_owner CHECK (
        (operation_scope = 'CHECKOUT' OR saga_id IS NULL) AND
        (operation_scope <> 'CHECKOUT' OR execution_status <> 'IN_PROGRESS' OR saga_id IS NOT NULL)
    );

CREATE VIEW order_summary AS
SELECT o.*, s.payment_status FROM customer_order o JOIN checkout_saga s ON s.id = o.id;
