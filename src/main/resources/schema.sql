-- Startup DDL also upgrades existing demo volumes; the old rate_bucket table is left intact.
CREATE TABLE IF NOT EXISTS rate_limit_state (
    client_id varchar(64) NOT NULL,
    algorithm varchar(32) NOT NULL CHECK (algorithm IN
        ('TOKEN_BUCKET', 'LEAKY_BUCKET', 'FIXED_WINDOW', 'SLIDING_WINDOW_LOG', 'SLIDING_WINDOW_COUNTER')),
    balance bigint NOT NULL CHECK (balance BETWEEN 0 AND 10000000),
    current_count bigint NOT NULL DEFAULT 0 CHECK (current_count BETWEEN 0 AND 10),
    previous_count bigint NOT NULL DEFAULT 0 CHECK (previous_count BETWEEN 0 AND 10),
    window_start bigint NOT NULL DEFAULT 0,
    updated_at bigint NOT NULL,
    PRIMARY KEY (client_id, algorithm)
);
CREATE TABLE IF NOT EXISTS rate_limit_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    client_id varchar(64) NOT NULL,
    algorithm varchar(32) NOT NULL DEFAULT 'SLIDING_WINDOW_LOG' CHECK (algorithm = 'SLIDING_WINDOW_LOG'),
    cost integer NOT NULL CHECK (cost IN (1, 3)),
    occurred_at bigint NOT NULL,
    FOREIGN KEY (client_id, algorithm) REFERENCES rate_limit_state(client_id, algorithm)
);
CREATE INDEX IF NOT EXISTS rate_limit_event_client_time ON rate_limit_event(client_id, occurred_at, id);
