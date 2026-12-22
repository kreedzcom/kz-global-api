-- Rename the existing leaderboard in place so every map keeps its winning run.
ALTER TABLE world_record RENAME TO global_best_time;
ALTER TABLE global_best_time RENAME CONSTRAINT world_record_pkey TO global_best_time_pkey;
ALTER TABLE global_best_time RENAME CONSTRAINT world_record_map_name_fkey TO global_best_time_map_name_fkey;
ALTER TABLE global_best_time RENAME CONSTRAINT world_record_record_id_fkey TO global_best_time_record_id_fkey;
ALTER TABLE global_best_time RENAME CONSTRAINT world_record_category_check TO global_best_time_category_check;
ALTER INDEX idx_world_record_category_map RENAME TO idx_global_best_time_category_map;
ALTER INDEX idx_world_record_record_id RENAME TO idx_global_best_time_record_id;
