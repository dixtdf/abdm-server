# abdm-server MCP tools

The MCP endpoint is a stateless Streamable HTTP JSON-RPC endpoint:

```json
{
  "mcpServers": {
    "abdm-server": {
      "transport": "streamable-http",
      "url": "http://127.0.0.1:6868/api/v1/mcp"
    }
  }
}
```

Replace the URL with the server address reachable by the AI client. The endpoint
supports `initialize`, `tools/list`, and `tools/call`. Call `tools/list` first.
When `AUTH_MODE=token`, send `Authorization: Bearer <ABDM_AUTH_TOKEN>` with every
MCP request. `GET /api/v1/health` remains public.

## Available tools

| Tool | Required input | Purpose |
| --- | --- | --- |
| `health` | none | Check server readiness. |
| `version` | none | Read server, engine and upstream versions. |
| `list_downloads` | none | List all download tasks and their current state. |
| `get_download` | `id` | Read one task, progress, parts, speed and error. |
| `create_download` | `url` | Create a task. Optional fields include `fileName`, `folder`, `connections`, `headers`, `cookies`, `referer`, `userAgent`, `proxy`, `speedLimit`, `checksum`, `hls`, `overwrite` and `startImmediately`. |
| `start_download` | `id` | Start a queued or held task. |
| `pause_download` | `id` | Pause a task and keep partial data. |
| `resume_download` | `id` | Resume a paused or recoverable task. |
| `set_download_connections` | `id`, `connections` | Change the connection count from 1 to 256. |
| `delete_download` | `id` | Remove a task. Set `deleteFile: true` only after explicit user confirmation. |
| `list_history` | none | Read finished and removed task history. Optional `limit` defaults to 100. |
| `clear_history` | none | Delete all history. Ask for confirmation before calling it. |
| `list_directories` | none | List folders below the configured download root. Optional `path`. |
| `get_settings` | none | Read server download settings. |
| `update_settings` | none | Patch server settings. Only supplied fields change. |
| `get_event_stream` | none | Return the WebSocket endpoint and event types for live progress. |

## Recommended download workflow

1. Call `health`, then `tools/list` if the MCP session is new.
2. Call `create_download` once with the direct file URL and `startImmediately: true`.
3. Save the returned task `id`. Use `get_download` for progress, or open the
   WebSocket from `get_event_stream` for push updates.
4. Report success only when the task state is `COMPLETED`, and return its `path`.
   For `FAILED`, `CANCELED` or `PAUSED`, report the state and `error.code`.
5. Before retrying an uncertain create call, use `list_downloads` to look for the
   same URL and destination. Never delete the downloaded file without confirmation.

## REST and WebSocket fallback

Every MCP tool maps to the REST contract in [api.md](api.md). The equivalent
routes include `GET /downloads`, `POST /downloads`, `GET /downloads/{id}`,
`POST /downloads/{id}/start`, `POST /downloads/{id}/pause`,
`POST /downloads/{id}/resume`, `PATCH /downloads/{id}/connections`,
`DELETE /downloads/{id}`, `GET/DELETE /history`, `GET /directories`, and
`GET/PUT /settings`. Live frames are available at `WS /api/v1/events`.

MCP tool results contain both a JSON text item in `content` and the same value in
`structuredContent`. Tool failures set `isError: true` and preserve the API error
code, such as `TASK_NOT_FOUND`, `DOWNLOAD_DIRECTORY_NOT_FOUND` or
`CHECKSUM_MISMATCH`.
