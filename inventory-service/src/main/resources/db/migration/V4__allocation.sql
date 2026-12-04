ALTER TABLE fulfilment_node
    ADD COLUMN latitude numeric(9,6) NOT NULL DEFAULT 0 CHECK (latitude BETWEEN -90 AND 90),
    ADD COLUMN longitude numeric(9,6) NOT NULL DEFAULT 0 CHECK (longitude BETWEEN -180 AND 180);
ALTER TABLE customer_order ADD COLUMN allocation_decision jsonb;
