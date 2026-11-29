# WebSocket Protocol

## Connection

Game servers connect to `ws(s)://<host>/ws/game` with an HTTP `Authorization` header:

```
Authorization: Bearer <32-char hex access key>
```

The key is the one returned when the server was registered via `POST /admin/servers`.  
A missing or invalid key closes the WebSocket with Ktor close code **`1008` (`VIOLATED_POLICY`)** and a short reason string (for example `Invalid or inactive token`).

---

## Envelope

Every **text** frame (both inbound and outbound) is a JSON object with this shape:

```json
{
  "msg_type": <int>,
  "msg_id":   <int64, optional, default 0>,
  "data":     { ... }
}
```

`msg_id` is an opaque value the plugin may set to correlate responses; the API echoes it back.  
Binary frames are used exclusively for **replay chunk uploads** (see below).

---

## Message types

### Inbound (plugin → API)

| `msg_type` | Name | Description |
|------------|------|-------------|
| `1` | `HELLO` | First message after connection — declares plugin version, checksum, current map |
| `2` | `MAP_CHANGE` | Server changed map |
| `3` | `PLAYER_JOIN` | Player connected to the server |
| `4` | `PLAYER_LEAVE` | Player disconnected |
| `5` | `WANT_MAP_INFO` | Request current WR data for a map |
| `6` | `WANT_COURSE_TOP` | Request leaderboard for a map / category |
| `7` | `WANT_PLAYER_RECORDS` | Request a player's personal records on a map |
| `8` | `ADD_RECORD` | Submit a completed run |
| `9` | `GET_REPLAY` | Request presigned URL for the current map's WR replay |
| `10` | `CHECK_MAP_APPROVAL` | Check whether queued work for a BSP may be sent |

### Outbound (API → plugin)

| `msg_type` | Name | Description |
|------------|------|-------------|
| `101` | `HELLO_ACK` | Connection accepted; includes heartbeat interval and optional map info |
| `102` | `MAP_INFO` | WR data for a map; also pushed to all servers on the same map when a world record changes (`msg_id` is `0`) |
| `103` | `COURSE_TOP` | Leaderboard entries |
| `104` | `PLAYER_RECORDS` | A player's personal times |
| `105` | `RECORD_ACK` | Confirmation of a submitted run |
| `106` | `FILE_ACK` | Confirmation of a replay upload |
| `108` | `GET_REPLAY_ACK` | Presigned HTTPS URL for the WR replay |
| `110` | `MAP_APPROVAL` | BSP approval decision or invalidation |
| `109` | `DEL_RECORD_NOTIFY` | Admin invalidated a record; delete local replay (`msg_id` is `0`) |
| `199` | `ERROR` | Error response |

---

## Payload schemas

### `HELLO` (1)

```json
{
  "plugin_version": "<semver>",
  "plugin_checksum": "aabbccdd...",
  "map_name": "kz_canyon"
}
```

- `plugin_version` is the exact embedded release version and must match an active `plugin_version` row.
- `plugin_checksum` is a hex-encoded 16-byte source fingerprint. The API accepts either registered platform fingerprint for that version. Release registration values are published in `kz-hello.txt`.
- If the plugin version is marked `is_cutoff = true` the connection is rejected.

### `HELLO_ACK` (101)

```json
{
  "heartbeat_interval": 30,
  "map_info": { ... }
}
```

`map_info` is included when the announced BSP is approved (see `MAP_INFO` below). WR-related fields may be `null` if no world record exists yet for that category.

---

### BSP approval

`HELLO` and `MAP_CHANGE` carry a `bsp` object with `sha256` and unsigned integer `crc32`, plus a string `map_load` identifying the server's current map load. The server may omit `bsp` while hashing or if it cannot read the file. Presence and ban checks continue for all maps.

`HELLO_ACK.data.approval` and `MAP_APPROVAL` (110) echo `map_name`, the reported `bsp`, and `map_load` when supplied. A non-null `generation` grants approval. Current-map `MAP_INFO` also echoes the BSP and map load. When a WR exists, `preferred_replay_uid` identifies the exact cached replay eligible for the global bot.

`CHECK_MAP_APPROVAL` (10) carries `map_name` and `bsp` for queued work, including earlier maps. The response echoes the request ID. Approval changes push a current-map decision or a map-name-only message that invalidates previous queue decisions for that name.

`ADD_RECORD` carries `bsp` and `approval_generation`. An obsolete approval returns `ERROR` with `code: "map_approval_obsolete"` and `retryable: false`. On a `FILE_ACK` with `status: true` and `playable: false`, the same code tells the module to preserve its local replay while retiring the upload. Replay validation compares the KRP header CRC32 to the approved BSP.

### `MAP_CHANGE` (2)

```json
{ "map_name": "kz_bhop_mix" }
```

### `MAP_INFO` / `WANT_MAP_INFO` (102 / 5)

Request:
```json
{ "map_name": "kz_canyon" }
```

Response:
```json
{
  "map_name": "kz_canyon",
  "wr_nub_steamid":  "STEAM_0:0:12345",
  "wr_nub_time_ms":  35420,
  "wr_pro_steamid":  "STEAM_0:0:67890",
  "wr_pro_time_ms":  28100,
  "type": 1,
  "length": 2,
  "difficulty": 4
}
```

WR fields are `null` when no world record exists for that category. Map metadata fields are omitted or `null` when not set on the `map` row.

**`type`** (integer, cs16kz `KZM_*` map type):

| Value | Meaning |
|-------|---------|
| `0` | Bhop |
| `1` | Climb |
| `2` | Slide |
| `3` | Mix |
| `4` | Special |

**`length`** (integer, length tier — stored as `length_tier` in the database):

| Value | Meaning |
|-------|---------|
| `0` | Very short |
| `1` | Short |
| `2` | Middle |
| `3` | Long |
| `4` | Very long |

**`difficulty`** (integer, cs16kz difficulty tier):

| Value | Meaning |
|-------|---------|
| `0` | Beginner |
| `1` | Easy |
| `2` | Easy–medium |
| `3` | Medium |
| `4` | Medium–hard |
| `5` | Hard |
| `6` | Hard–extreme |
| `7` | Extreme |
| `8` | Extreme–death |
| `9` | Death |

In the database, `type` may be stored as a name (`bhop`, `climb`, …) or numeric string; the API always sends the integer enum on the wire.

---

### `PLAYER_JOIN` (3)

```json
{
  "steamid":  "STEAM_0:0:12345",
  "nickname": "xX_speedrunner_Xx"
}
```

The API upserts the player row and responds with:

```json
{ "steamid": "STEAM_0:0:12345", "is_banned": false }
```

(`is_banned` is always `false` in the current implementation — ban logic is planned.)

### `PLAYER_LEAVE` (4)

```json
{ "steamid": "STEAM_0:0:12345" }
```

No response is sent.

---

### `WANT_COURSE_TOP` (6)

```json
{
  "map_name": "kz_canyon",
  "category": "pro",
  "limit":    10,
  "offset":   0
}
```

- `category`: `"nub"` (all runs) or `"pro"` (runs with **`gochecks == 0`** only). Default `"nub"`.
- `limit`: 1–100. `offset`: pagination start.

`COURSE_TOP` (103) response:

```json
{
  "map_name": "kz_canyon",
  "category": "pro",
  "entries": [
    { "rank": 1, "steamid": "STEAM_0:0:1", "nickname": "player1", "time_ms": 28100, "checkpoints": 12, "gochecks": 0 },
    { "rank": 2, "steamid": "STEAM_0:0:2", "nickname": "player2", "time_ms": 30450, "checkpoints": 12, "gochecks": 0 }
  ]
}
```

---

### `WANT_PLAYER_RECORDS` (7)

```json
{ "steamid": "STEAM_0:0:12345", "map_name": "kz_canyon", "limit": 50 }
```

`limit` is optional (default **50**, max **100**). Results are ordered by `time_ms` ascending.

`PLAYER_RECORDS` (104) response:

```json
{
  "steamid": "STEAM_0:0:12345",
  "records": [
    { "map_name": "kz_canyon", "time_ms": 29500, "record_id": "<uuid>", "checkpoints": 12, "gochecks": 0 },
    { "map_name": "kz_canyon", "time_ms": 31000, "record_id": "<uuid>", "checkpoints": 12, "gochecks": 2 }
  ]
}
```

Only records that are not flagged and not waiting on a replay (`leaderboard_pending`) are returned.

---

### `ADD_RECORD` (8)

```json
{
  "steamid":     "STEAM_0:0:12345",
  "map_name":    "kz_canyon",
  "time_ms":     28950,
  "local_uid":   "server-side-unique-string",
  "checkpoints": 12,
  "gochecks":    0
}
```

- `local_uid` is a server-generated string used for idempotency. Submitting the same run and `local_uid` twice from the same game server returns the original record ID. A UID may use up to 63 ASCII letters, digits, underscores, or hyphens.
- `gochecks` — required non-negative integer: go-check count. **`gochecks == 0`** → **pro** only; **`gochecks > 0`** → **nub** only.
- `checkpoints` — required non-negative integer: how many checkpoints were touched in the run (aggregate count only; no per-segment times). If **`gochecks > 0`**, **`checkpoints` must be greater than zero** (a positive go-check count without any checkpoint is rejected as invalid).

`RECORD_ACK` (105) response:

```json
{
  "id":        "01970000-0000-7000-0000-000000000000",
  "local_uid": "server-side-unique-string",
  "is_pb":     false
}
```

`id` is the global UUIDv7 assigned by the API. `is_pb` is `false` on submission and duplicate acknowledgment. Ranking waits for successful replay validation.

---

### World record push (uses `MAP_INFO` / 102)

When a world record changes, the API pushes **`MAP_INFO` (`msg_type` 102)** with `msg_id` `0` to every connected game server currently on that map (same JSON shape as the `WANT_MAP_INFO` response). There is no separate `WR_BROADCAST` message type in the current implementation. Servers that are offline or on another map miss the push and resync on the next `MAP_CHANGE` or `WANT_MAP_INFO`.

### `GET_REPLAY` (9)

```json
{ "map_name": "kz_canyon" }
```

- Rate-limited (same bucket as `WANT_COURSE_TOP`).
- **`map_name` must match the session's current map** — cross-map requests are rejected with `ERROR`.
- Returns presigned URL for the **world record replay** only. **Pro WR replay is returned when available.** Nub is returned only when the map has no pro WR. If a pro WR exists but its replay is not uploaded yet, the request fails with `ERROR` (no nub fallback).

### `GET_REPLAY_ACK` (108)

```json
{
  "record_id": "<uuid>",
  "url": "https://...",
  "local_uid": "0_00012345_steam_abc",
  "map_name": "kz_canyon"
}
```

- `url` — HTTPS presigned GET URL, valid for **1 hour**.
- Plugin downloads via HTTPS only, validates zstd magic, saves to `kz_global/replays/{map_name}/.global/{sha256}/{local_uid}_{record_id}.krpz`.

### `DEL_RECORD_NOTIFY` (109)

Broadcast when an admin deletes or flags a record (`msg_id` `0`):

```json
{
  "record_id": "<uuid>",
  "map_name": "kz_canyon",
  "local_uid": "0_00012345_steam_abc"
}
```

Sent only to servers currently on `map_name`. Plugin deletes the local replay file and resets the SR bot if it was playing that replay.

### `ERROR` (199)

```json
{ "message": "human-readable description" }
```

The API echoes the inbound `msg_id` when available. For `ADD_RECORD`, `data.retryable` is `true` for temporary failures and `false` for explicit record rejection. Preserve the submission and replay if the outcome is retryable or the disposition is missing or invalid.

---

## Replay chunk upload (binary frames)

After a run is accepted with `RECORD_ACK`, the plugin may upload the replay as a sequence of binary frames. Each frame has this layout:

```
┌──────────── 92-byte ws_uchunk_header (packed, little-endian) ─────────────┐
│ local_uid[64] │ id u64 │ crc32 i32 │ chunk_index u64 │ chunk_total u64 │
└────────────────────────────────────────────────────────────────────────────┘
│  data (variable length)                                                      │
└────────────────────────────────────────────────────────────────────────────┘
```

- `local_uid` — null-terminated UTF-8, same value used in `ADD_RECORD`.
- `id` — legacy uint64 field from the plugin; ignored by the API.
- `crc32` — CRC32 checksum of the `data` portion only.
- `chunk_index` — 0-based chunk index (uint64 on the wire; must fit in a 32-bit range for the API).
- `chunk_total` — total number of chunks in this upload (uint64 on the wire; bounded server-side).

Once all chunks are received and CRC-validated, the API assembles them and verifies the ZSTD magic header (`0x28 0xB5 0x2F 0xFD`). It then decompresses the body (capped at 100 MiB) and checks that it is a KRP v1 file: magic, version, and section sizes. Frame bytes are not reconstructed. The 256-byte header must match the submitted run's SteamID, map name, checkpoints, and gochecks.

For a pending run, the API stages each upload under a unique object key, then commits a single replay outcome for the record. Personal-best and world-record updates commit with the chosen replay key. An interrupted upload can retry under the same record ID. The API prunes files outside the replay retention limit. A replay that does not decode or whose header does not match is kept off the leaderboards and stored for review. Its record is flagged when the evidence key commits. A storage failure returns `status: false` so the upload can retry.

`FILE_ACK` (106) response:

```json
{ "local_uid": "server-side-unique-string", "status": true, "playable": true }
```

`status: false` leaves the upload pending for retry. `status: true` allows the plugin to retire the upload. Only `playable: true` permits adding the replay to the playback cache. `playable: false` covers flagged evidence or a rejected duplicate whose record already has a durable replay outcome. Update the API and plugin together to apply this distinction. Older APIs omit `playable`.

---

## Session lifecycle

```
WS connect
  └─ auth check (Bearer token) → resolves game server id
  └─ register in ConnectedServersRegistry (session bound to that id)
  └─ HELLO expected as first application message
       └─ plugin version / checksum validation
       └─ HELLO_ACK (binds plugin_version_id for later ADD_RECORD)
  └─ normal message exchange
  └─ server disconnect / error
       └─ unregister from ConnectedServersRegistry
       └─ graceful close on API shutdown via ConnectedServersRegistry.closeAll()
```

The API does **not** enforce a HELLO timeout; if the plugin never sends `HELLO`, the TCP/WebSocket session stays open and the game server id from the token remains registered, but **`ADD_RECORD` is rejected** until a valid `HELLO` has been processed (plugin version id is unset).
