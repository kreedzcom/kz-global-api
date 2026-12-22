# Database Schema

Public pages use the global best time primary key for map/category order. Migration V8 indexes each personal-best table by map and record ID and indexes runs by map, time and SteamID for per-map ordering.

Migration V11 adds indexes for recent replays by eligibility flags, submission time, and run ID. The second index starts with the map name for exact-map filtering.

Migration V12 adds indexes for sorting global best times by category and map, player nickname, checkpoints, and gochecks. An index on `global_best_time.record_id` supports looking up the current leader from a run. Map and time sorts use existing indexes.

### Upgrading to V13

V13 renames the leaderboard table to `global_best_time` and renames its constraints and indexes in place. Each map and category keeps the same run ID and replay reference.

Use a maintenance window. Stop the old API instances and take a verified PostgreSQL backup before starting the new API. The old application cannot access the renamed table. Deploy the website and game modules with the new REST and WebSocket contracts before reopening traffic. Verify the leaderboard count and sample run IDs against the backup.

PostgreSQL in production. Flyway manages all migrations from `src/main/resources/db/migration/`.  
H2 (PostgreSQL compatibility mode) is used in tests — see `TestDatabase` in `src/test`.

### Upgrading from the original V2 schema

V2 retains the original `UNIQUE (local_uid)` constraint. V9 upgrades it to `UNIQUE (server_id, local_uid)` while preserving existing records, replay keys, and leaderboard references. Flyway validates the original V2 and then applies the pending migrations.

Take a database backup before upgrading from a release older than V6. Use a maintenance window and stop the older API instances before starting the new build because V6 drops `player.ip_address`, which those instances still access.

If a database was initialized using the short-lived rewritten V2 (checksum `1313766465`), review its Flyway history and actual schema separately before deploying this release. The original V2 checksum is `1123810387`.

---

## Entity-relationship overview

```
game_server ──┬──< map_record >── player
              │         │
plugin_version┘         ├── best_nub_record  (player × map)
                        ├── best_pro_record  (player × map)
                        └── global_best_time     (map × category)

map ──< map_minimum_time
map ──< map_record (map_name FK)
map ──< global_best_time (map_name FK)

game_server ──< event_log
game_server ──< replay_upload_session
```

---

## Tables

### `game_server` (V1)

Represents a registered CS 1.6 server.

| Column | Type | Notes |
|--------|------|-------|
| `id` | `SERIAL` PK | Auto-increment integer |
| `name` | `VARCHAR(255)` UNIQUE NOT NULL | Human-readable label |
| `access_key` | `BYTEA` UNIQUE NOT NULL | 16-byte random key used for WS authentication |
| `active` | `BOOLEAN` NOT NULL | `false` = deactivated (soft-delete); open WS sessions are also disconnected |
| `last_connected_at` | `TIMESTAMPTZ` | Updated on each successful WS auth |
| `allowed_ips` | `VARCHAR(1024)` | Optional comma-separated client IPs; empty = no restriction (V5) |
| `game_address` | `VARCHAR(259)` | Optional game host and port for joining through Steam (V14). NULL hides the server from the browser. |
| `created_at` | `TIMESTAMPTZ` NOT NULL | Set by DB default |

Admin can set `allowed_ips` on create (`POST /admin/servers`) or `PATCH /admin/servers/{id}`.

The same requests accept `game_address`, for example `kz.example.org:27015`. On PATCH, omit a field to preserve it or send an empty string to clear it. Changing the game address leaves the plugin IP allowlist and access key intact. V14 leaves existing addresses unset and is compatible with older instances.

---

### `plugin_version` (V1)

Tracks published plugin builds.

| Column             | Type                   | Notes                                                       |
|--------------------|------------------------|-------------------------------------------------------------|
| `id`               | `SERIAL` PK            |                                                             |
| `semver`           | `VARCHAR(50)` NOT NULL | Semantic version string; must match `plugin_version.semver` |
| `checksum_linux`   | `BYTEA` NOT NULL       | Expected binary checksum for the Linux `.so`                |
| `checksum_windows` | `BYTEA` NOT NULL       | Expected binary checksum for the Windows `.dll`             |
| `is_cutoff`        | `BOOLEAN` NOT NULL     | `true` = the API rejects connections from this version      |
| `created_at`       | `TIMESTAMPTZ` NOT NULL |                                                             |

The `HELLO` handler validates `plugin_version` + `plugin_checksum` (Linux) against this table.

---

### `player` (V1, `ip_address` dropped V6)

A Steam player seen on at least one server. Player IP addresses are not stored.

| Column | Type | Notes |
|--------|------|-------|
| `steamid` | `VARCHAR(32)` PK | Steam2 ID format, e.g. `STEAM_0:0:12345` |
| `last_nickname` | `VARCHAR(64)` NOT NULL | Updated on every `PLAYER_JOIN` |
| `first_seen_at` | `TIMESTAMPTZ` NOT NULL | |
| `last_seen_at` | `TIMESTAMPTZ` NOT NULL | |
| `is_banned` | `BOOLEAN` NOT NULL DEFAULT `false` | When `true`, `ADD_RECORD` is rejected and join ack reports banned (V5) |

`steamid` is a natural key (VARCHAR PK, not an auto-increment). Use `upsert` — not `insert` — when writing from Exposed lambdas (Kotlin column name shadows outer variables; always capture to a local `val` first).

---

### `map` (V1, `length_tier` V4)

A map seen by the system.

| Column | Type | Notes |
|--------|------|-------|
| `name` | `VARCHAR(255)` PK | e.g. `kz_canyon` |
| `checksum` | `VARCHAR(64)` | Optional map file checksum |
| `type` | `VARCHAR(32)` | Map type name (`bhop`, `climb`, `slide`, `mix`, `special`) or numeric string `0`–`4`; exposed on the wire as integer enum in `MAP_INFO` |
| `length` | `REAL` | Reserved; not used in `MAP_INFO` today |
| `length_tier` | `INTEGER` | Length tier enum `0`–`4` (very short … very long); sent as JSON field `length` in `MAP_INFO` |
| `difficulty` | `INTEGER` | Difficulty tier enum `0`–`9` (beginner … death); sent as `difficulty` in `MAP_INFO` |

All columns except `name` are nullable for forward compatibility. Maps are created lazily via `INSERT IGNORE` when a record is submitted (name only until metadata is seeded).

---

### `map_minimum_time` (V1)

Anti-cheat minimum run time per map.

| Column | Type | Notes |
|--------|------|-------|
| `map_name` | `VARCHAR(255)` PK → `map(name)` | |
| `min_time_ms` | `BIGINT` NOT NULL | Submissions below this are `Rejected` |
| `updated_by` | `VARCHAR(255)` NOT NULL | Admin identifier |
| `updated_at` | `TIMESTAMPTZ` NOT NULL | |

---

### `event_log` (V1)

Append-only audit trail.

| Column | Type | Notes |
|--------|------|-------|
| `id` | `BIGSERIAL` PK | |
| `server_id` | `INTEGER` → `game_server(id)` | Nullable — admin actions have no server |
| `event_type` | `VARCHAR(64)` NOT NULL | e.g. `record_submitted`, `server_deactivated` |
| `payload` | `TEXT` NOT NULL | JSON string with event-specific detail |
| `created_at` | `TIMESTAMPTZ` NOT NULL | |

Indexed on `event_type` and `created_at`.

---

### `map_record` (V2)

A single completed run.

| Column | Type | Notes |
|--------|------|-------|
| `id` | `UUID` PK | UUIDv7 — time-ordered, assigned by the API |
| `server_id` | `INTEGER` NOT NULL → `game_server(id)` | Which server submitted this run |
| `player_steamid` | `VARCHAR(32)` NOT NULL → `player(steamid)` | |
| `map_name` | `VARCHAR(255)` NOT NULL → `map(name)` | |
| `time_ms` | `BIGINT` NOT NULL | Run time in milliseconds |
| `checkpoints` | `INTEGER` NOT NULL | Aggregate count of checkpoints touched in the run (not split times). Must be **`> 0`** whenever **`gochecks > 0`** (enforced on ingest). |
| `gochecks` | `INTEGER` NOT NULL | Go-check count; **`gochecks == 0`** → **pro** only; **`> 0`** → **nub** only |
| `local_uid` | `VARCHAR(64)` NOT NULL | Idempotency key. The pair `(server_id, local_uid)` is unique. |
| `community_name` | `VARCHAR(23)` nullable | Display name from the accepted KRP v2 replay (V10). Retained after replay pruning. |
| `replay_r2_key` | `VARCHAR(255)` | R2 object key once replay is uploaded (`replays/{uuid}.krpz`) |
| `flagged` | `BOOLEAN` NOT NULL DEFAULT `false` | Anti-cheat review flag |
| `flag_reason` | `VARCHAR(255)` | Why an uploaded replay was flagged (V7). Null until then |
| `reviewed` | `BOOLEAN` NOT NULL DEFAULT `false` | Set when admin has reviewed the record |
| `leaderboard_pending` | `BOOLEAN` NOT NULL DEFAULT `false` | `true` until a replay with a matching header is accepted (V5) |
| `plugin_version_id` | `INTEGER` NOT NULL → `plugin_version(id)` | Which plugin build submitted it |
| `created_at` | `TIMESTAMPTZ` NOT NULL | |

Indexes: `(player_steamid, map_name)`, `map_name`, `time_ms`, `flagged`.

---

### `best_nub_record` (V2)

Denormalised per-player best time in the **nub** category (runs with **`gochecks > 0`**).

| Column | Type | Notes |
|--------|------|-------|
| `player_steamid` | `VARCHAR(32)` → `player` | Composite PK |
| `map_name` | `VARCHAR(255)` → `map` | Composite PK |
| `record_id` | `UUID` → `map_record(id)` ON DELETE CASCADE | |

Upserted by `RecordService` whenever a player beats their own nub best.

---

### `best_pro_record` (V2)

Same structure as `best_nub_record` but for the **pro** category (**`gochecks == 0`** on the referenced `map_record`).

---

### `global_best_time` (created in V2, renamed in V13)

The single fastest run globally per map + category.

| Column | Type | Notes |
|--------|------|-------|
| `map_name` | `VARCHAR(255)` → `map` | Composite PK |
| `category` | `VARCHAR(3)` CHECK `IN ('nub','pro')` | Composite PK |
| `record_id` | `UUID` → `map_record(id)` ON DELETE CASCADE | |

Updated by `RecordService` when a Pro or Nub personal best beats the global best time for its category.
A `KzEvent.NewGlobalBestTime` is emitted after the transaction, which `BroadcastService` uses to push updated `MAP_INFO` to all live servers on that map.

---

### V5 security columns

Migration `V5__security.sql` adds `player.is_banned`, `game_server.allowed_ips`, and `map_record.leaderboard_pending` (see table sections above).

---

### `replay_upload_session` (V3)

Tracks in-flight multi-chunk replay uploads (schema only — current state is held in memory by `ReplayService`).

| Column | Type | Notes |
|--------|------|-------|
| `local_uid` | `VARCHAR(64)` PK | Matches `map_record.local_uid` |
| `server_id` | `INTEGER` NOT NULL → `game_server(id)` | |
| `received_chunks` | `INTEGER` NOT NULL DEFAULT 0 | |
| `total_chunks` | `INTEGER` NOT NULL | |
| `started_at` | `TIMESTAMPTZ` NOT NULL | |

---

## Key design decisions

**UUIDv7 primary keys** — `map_record.id` uses time-ordered UUIDs (v7). This keeps B-tree inserts sequential (no random page splits), embeds creation time, and avoids auto-increment integer overflow at scale.

**Denormalised leaderboard tables** — `best_nub_record`, `best_pro_record`, and `global_best_time` are write-through caches updated when a replay passes validation (`RecordService.finalizePendingLeaderboard`) or on admin mutations (`LeaderboardRepairService` in `RecordAdminService`). Flagged records (`map_record.flagged = true`) are excluded from recompute. This makes leaderboard queries O(1) lookups instead of full aggregations.

**Soft deletes for servers** — `game_server.active = false` instead of `DELETE`. This preserves `map_record` foreign-key integrity and the audit trail.

**Nullable map metadata** — all columns in `map` except `name` are nullable so maps can be created lazily on first record submission without requiring any prior admin setup.

**`gochecks` and `checkpoints` on `map_record`** — both are required on every run. **`gochecks == 0`** → **pro** leaderboard only; **`gochecks > 0`** → **nub** only. **`checkpoints`** is the aggregate checkpoint touch count; if **`gochecks > 0`**, the API rejects **`checkpoints == 0`** as an impossible combination.
