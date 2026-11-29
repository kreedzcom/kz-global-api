ALTER TABLE map_record
    ADD CONSTRAINT uq_map_record_server_uid UNIQUE (server_id, local_uid);

ALTER TABLE map_record
    DROP CONSTRAINT map_record_local_uid_key;
