# Public REST API

Use HTTPS on the deployment's API hostname. Browser clients can issue credential-free requests from any origin. A global best time is the fastest eligible run for a map and category across participating servers.

- `GET /v1/overview` returns counts for `ranked_maps`, `ranked_players`, `global_best_times` and `global_best_time_replays`. The last count includes only global best times with a retained replay. The counts can be cached for up to five minutes.
- `GET /v1/maps` lists ranked maps by name. Each response includes `total_count`, the number of distinct ranked maps across all pages. Use `?page=2&limit=20` to jump to maps 21 through 40. Pages start at 1. A page beyond the last returns an empty list and the total. Use either `page` or `cursor` in a request.
- `GET /v1/global-best-times` lists global best times by map name and category by default. Filter by `category` or an exact `map` name. Use `has_replay=true` to list only global best times with an associated replay. Set `sort` to `map`, `jumper` (nickname), `category`, `time`, `checkpoints`, or `gochecks`. Prefix the field with `-` for descending order, as in `sort=-time`. Ties use ascending map name and category.
- `GET /v1/replays` lists eligible runs with retained replays, including runs outside the current best-time tables. Filter by `category` or an exact `map` name. Set `best_only=true` to limit the feed to current global best times. Each item includes `submitted_at` in UTC. Results sort newest first by submission time, then by run ID descending. Use `/v1/records/{id}/replay` to watch a specific run.
- `GET /v1/maps/{map}/leaderboard` lists one personal best per runner for the selected category, ordered by ascending time and then SteamID. A ranked map with no entries in the selected category has an empty collection.
- `GET /v1/maps/{map}/replay` redirects to the compressed KRP replay of the current global best time using HTTP 307. Follow the redirect with GET. The signed URL expires after five minutes. Request the API resource again for a fresh URL.

- `GET /v1/players` lists runners with an eligible personal best, ordered by SteamID.
- `GET /v1/players/{steamid}/personal-bests` lists their bests by map, pro before nub. Accepts an optional category filter and returns an empty collection when there are no matches.
- `GET /v1/records/{id}` returns an eligible run by its UUID. Its `community_name` field contains the server-reported name from the accepted KRP v2 replay. It is `null` for older records and unavailable names, and survives replay pruning. `GET /v1/records/{id}/replay` returns a fresh 307 for that run when it has retained replay bytes. A withdrawn or unavailable run returns 404.

Run responses include `has_replay` for discoverability. A replay can be pruned or withdrawn after a listing is served.

Map-specific resources default to `pro`. Map names are case-sensitive. A missing ranked map or replay returns 404. Flagged records and runs pending verification are excluded. SteamIDs and nicknames are public. Replay files also contain the runner's SteamID.

## Numbered player pages

Add `page=1` or another positive page number to either player collection to opt into numbered pages. Pass `limit` as usual. Each response contains `items`, `page`, `total_pages` and `total_count` for the filtered results. Pages beyond the end are empty. Use the next Link or request a specific page. Do not mix `page` and `cursor`.

- `/v1/players?page=1&search=runner&sort=-last_seen` matches a literal substring of the nickname or SteamID, ignoring case (64 characters maximum). Sort by `nickname`, `last_seen`, `personal_bests`, `maps` or `global_best_times`. The default is `-last_seen`. Ties use ascending SteamID.
- `/v1/players/STEAM_0:0:1/personal-bests?page=1&category=pro&search=kz_&sort=-submitted_at` searches map names the same way (255 characters maximum). Sort by `map` (default), `time` or `submitted_at`. Each item includes its UTC submission date and `is_global_best_time`. The unfiltered `player` summary remains available on empty pages and is omitted for unranked SteamIDs.

Both `search` and `sort` require numbered mode. Prefix a sort with `-` for descending order. Player stats include distinct maps with personal bests, Pro and Nub counts for current personal bests, standing global best times and all eligible runs including superseded times. All dates use UTC. First seen records the first appearance, last run the most recent eligible submission, and last seen the later of a recorded join or eligible submission. It does not indicate continuous presence or a disconnect time.

## Reading cursor collections

Each page contains `items` and `next_cursor`. Follow the relative URL in the HTTP `Link` header with `rel="next"`, or submit `next_cursor` as `cursor` using the same resource, filters and sort order. The last page has a null cursor. The default page size is 25 and the maximum is 100. Rankings can change between pages.

Successful pages have an ETag and permit up to 15 seconds of caching. Send `If-None-Match` on a later GET to receive 304 when the representation matches. HEAD returns collection metadata. OPTIONS lists the supported methods. Signed redirects and application errors use `Cache-Control: no-store`.

```sh
curl -i "https://${API_DOMAIN}/v1/maps?limit=5"
curl "https://${API_DOMAIN}/v1/global-best-times?category=nub"
curl "https://${API_DOMAIN}/v1/maps/${MAP}/leaderboard?category=pro"
curl --fail --location "https://${API_DOMAIN}/v1/maps/${MAP}/replay?category=pro" -o global-best-time.krpz
```

Invalid parameters return 400. Unsupported methods return 405 with an Allow header. The default edge quota is 20 requests per second per source IP with a burst of 40. A rate-limited client receives 429. A saturated public reader returns 503 with `Retry-After`. Honor that header when present and back off on repeated throttling. Application errors use `application/problem+json`. Edge-generated responses can have a different content type.

Browse Swagger UI at `/v1/docs` on the API host. It loads the [public OpenAPI contract](../src/main/resources/openapi.json) from `/v1/openapi.json`. For either replay GET, choose **Try it out**, enter the map or record ID, and choose **Open download**. The browser follows the storage redirect in a new tab.

The method, status, and cache-validator behavior follows [HTTP Semantics](https://www.rfc-editor.org/rfc/rfc9110). The public error format follows [Problem Details for HTTP APIs](https://www.rfc-editor.org/rfc/rfc9457).
