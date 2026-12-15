CREATE INDEX idx_world_record_category_map ON world_record(category, map_name);
CREATE INDEX idx_world_record_record_id ON world_record(record_id);
CREATE INDEX idx_player_nickname ON player(last_nickname);
CREATE INDEX idx_map_record_checkpoints ON map_record(checkpoints);
CREATE INDEX idx_map_record_gochecks ON map_record(gochecks);
