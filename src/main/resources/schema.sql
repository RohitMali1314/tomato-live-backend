CREATE TABLE IF NOT EXISTS actors (
 id VARCHAR(64) PRIMARY KEY, role VARCHAR(16) NOT NULL, lat DOUBLE PRECISION, lng DOUBLE PRECISION,
 capacity INT NOT NULL DEFAULT 0, load_count INT NOT NULL DEFAULT 0,
 CHECK (load_count >= 0 AND load_count <= capacity)
);
CREATE TABLE IF NOT EXISTS rider_locations (
 rider_id VARCHAR(64) PRIMARY KEY REFERENCES actors(id),
 lat DOUBLE PRECISION NOT NULL, lng DOUBLE PRECISION NOT NULL, seen_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS loc_geo ON rider_locations(lat,lng);
CREATE INDEX IF NOT EXISTS loc_seen ON rider_locations(seen_at);
CREATE TABLE IF NOT EXISTS orders (
 id VARCHAR(64) PRIMARY KEY, customer_id VARCHAR(64) NOT NULL REFERENCES actors(id),
 restaurant_id VARCHAR(64) NOT NULL REFERENCES actors(id), rider_id VARCHAR(64) REFERENCES actors(id),
 status VARCHAR(16) NOT NULL, total DECIMAL(12,2) NOT NULL, paid BOOLEAN NOT NULL DEFAULT FALSE,
 pickup_lat DOUBLE PRECISION NOT NULL, pickup_lng DOUBLE PRECISION NOT NULL,
 drop_lat DOUBLE PRECISION NOT NULL, drop_lng DOUBLE PRECISION NOT NULL,
 created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL, assigned_at BIGINT,
 idem_key VARCHAR(200) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 UNIQUE(customer_id,idem_key)
);
CREATE INDEX IF NOT EXISTS order_rider_status ON orders(rider_id,status);
CREATE TABLE IF NOT EXISTS dispatch_jobs (
 order_id VARCHAR(64) PRIMARY KEY REFERENCES orders(id),
 due_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS jobs_due ON dispatch_jobs(due_at);
CREATE TABLE IF NOT EXISTS offers (
 id VARCHAR(64) PRIMARY KEY, order_id VARCHAR(64) NOT NULL REFERENCES orders(id),
 rider_id VARCHAR(64) NOT NULL REFERENCES actors(id), status VARCHAR(16) NOT NULL,
 expires_at BIGINT NOT NULL, created_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS offers_order_status ON offers(order_id,status);
CREATE INDEX IF NOT EXISTS offers_rider_status ON offers(rider_id,status,expires_at);
CREATE TABLE IF NOT EXISTS payment_events (
 id VARCHAR(150) PRIMARY KEY, order_id VARCHAR(64) NOT NULL REFERENCES orders(id),
 processed_at BIGINT NOT NULL
);
