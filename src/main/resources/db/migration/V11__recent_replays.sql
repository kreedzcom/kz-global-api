CREATE INDEX idx_map_record_recent_replays
    ON map_record (flagged, leaderboard_pending, created_at DESC, id DESC);

CREATE INDEX idx_map_record_recent_replays_by_map
    ON map_record (map_name, flagged, leaderboard_pending, created_at DESC, id DESC);
