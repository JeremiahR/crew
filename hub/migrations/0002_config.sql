-- Synced per-platform Crew configuration (desktop + iOS)

ALTER TABLE accounts ADD COLUMN config_version INTEGER NOT NULL DEFAULT 0;
ALTER TABLE accounts ADD COLUMN config_json TEXT NOT NULL DEFAULT '{"desktop":{},"ios":{}}';
