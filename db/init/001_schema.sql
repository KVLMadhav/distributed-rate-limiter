CREATE TABLE rate_bucket (
    client_id varchar(64) PRIMARY KEY,
    tokens numeric(20, 6) NOT NULL CHECK (tokens >= 0 AND tokens <= 10),
    updated_at timestamptz NOT NULL
);
