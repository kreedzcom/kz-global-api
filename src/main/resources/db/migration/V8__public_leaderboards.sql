CREATE INDEX idx_best_pro_map_record ON best_pro_record(map_name, record_id);
CREATE INDEX idx_best_nub_map_record ON best_nub_record(map_name, record_id);
CREATE INDEX idx_map_record_leaderboard_order ON map_record(map_name, time_ms, player_steamid);
