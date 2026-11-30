CREATE TABLE replay_upload_attempt (
    object_key VARCHAR(255) PRIMARY KEY,
    record_id UUID NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    cleanup_at TIMESTAMP WITH TIME ZONE NOT NULL,
    claimed BOOLEAN NOT NULL DEFAULT FALSE,
    deleted_once BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE INDEX idx_replay_attempt_cleanup ON replay_upload_attempt (cleanup_at);
