# Global map whitelist

Approve an exact, case-sensitive BSP through the private admin listener using the existing admin bearer key. A newly approved map appears in the public catalog with empty rankings.

## Approve a BSP

Compute SHA-256 and IEEE CRC32 from the same BSP that game servers will install. Pass the map name without the `.bsp` extension.

```bash
map=kz_example
body=$(python3 - "cstrike/maps/$map.bsp" <<'PY'
import hashlib
import json
import pathlib
import sys
import zlib

bsp = pathlib.Path(sys.argv[1]).read_bytes()
print(json.dumps({"sha256": hashlib.sha256(bsp).hexdigest(), "crc32": zlib.crc32(bsp)}))
PY
)
curl --fail-with-body -X PUT "$ADMIN_URL/admin/map-whitelist/$map" \
  -H "Authorization: Bearer $ADMIN_BEARER_KEY" \
  -H 'X-Admin-Actor: map-curator' \
  -H 'Content-Type: application/json' --data-binary "$body"
```

- `GET /admin/map-whitelist` lists active and archived revisions with `map_name`, `bsp`, and `active`.
- `PUT /admin/map-whitelist/{mapName}` approves the supplied BSP and archives the previous one. The route returns 204 on success and 409 if a known SHA-256 is supplied with a conflicting CRC32.
- `DELETE /admin/map-whitelist/{mapName}` revokes the current approval and returns 204. Repeating an unchanged operation leaves the approval generation and audit log intact. Review changes in `MAP_WHITELIST_CHANGED` events.

Reapproving an exact archived BSP restores eligible completed runs and their retained replays. A different BSP starts with empty rankings. Each new approval has a fresh generation. Pending submissions and uploads from older generations are retired. Previously issued storage URLs remain usable until they expire.

Set minimum times through `/admin/map-times` after approval. A threshold stays with that BSP revision. Previous name-only thresholds require review and re-entry.

## Rollout

1. Back up the development database and confirm the migration target. The whitelist migration removes pre-launch runs without verified BSP identity, derived rankings, and legacy upload sessions. It tracks referenced replay object keys for asynchronous deletion and starts with an empty whitelist.
2. Deploy the updated API and register the rebuilt x86 modules' checksums through the private plugin-version API. Switch game servers to the updated modules and mark older versions cutoff.
3. On a staging server with an excluded BSP, connect a player, verify the join and ban response, and finish a run. Confirm the run produces a local replay and the server sends zero `ADD_RECORD` messages and zero binary replay chunks.
