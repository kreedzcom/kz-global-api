CREATE TABLE map_revision (
    map_name VARCHAR(255) NOT NULL REFERENCES map(name),
    bsp_sha256 VARCHAR(64) NOT NULL,
    bsp_crc32 BIGINT NOT NULL CHECK (bsp_crc32 BETWEEN 0 AND 4294967295),
    min_time_ms BIGINT,
    min_time_updated_by VARCHAR(64),
    min_time_updated_at TIMESTAMP WITH TIME ZONE,
    PRIMARY KEY (map_name, bsp_sha256)
);

ALTER TABLE map ADD COLUMN active_bsp_sha256 VARCHAR(64);
ALTER TABLE map ADD COLUMN approval_generation VARCHAR(36);
ALTER TABLE map ADD FOREIGN KEY (name, active_bsp_sha256) REFERENCES map_revision(map_name, bsp_sha256);
ALTER TABLE map_record ADD COLUMN bsp_sha256 VARCHAR(64);
ALTER TABLE map_record ADD COLUMN approval_generation VARCHAR(36);
ALTER TABLE map_record ADD FOREIGN KEY (map_name, bsp_sha256) REFERENCES map_revision(map_name, bsp_sha256);
CREATE INDEX ix_map_record_revision ON map_record(map_name, bsp_sha256, player_steamid);
CREATE INDEX ix_map_active_revision ON map(active_bsp_sha256);

-- Pre-launch cleanup. Keep an inventory until the corresponding objects are deleted.
CREATE TABLE legacy_replay_cleanup (object_key VARCHAR(255) PRIMARY KEY);
INSERT INTO legacy_replay_cleanup
    SELECT DISTINCT replay_r2_key FROM map_record WHERE replay_r2_key IS NOT NULL;
DELETE FROM best_pro_record;
DELETE FROM best_nub_record;
DELETE FROM world_record;
DELETE FROM replay_upload_session;
DELETE FROM map_record WHERE bsp_sha256 IS NULL;
