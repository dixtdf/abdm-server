# abdm-server MCP 工具

MCP 端点是无状态的 Streamable HTTP JSON-RPC 接口：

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

请将 URL 替换为 AI 客户端可访问的服务器地址。端点支持
`initialize`、`tools/list` 和 `tools/call`，连接后先调用 `tools/list` 探索工具。
如果 `AUTH_MODE=token`，每次 MCP 请求都要携带
`Authorization: Bearer <ABDM_AUTH_TOKEN>`。`GET /api/v1/health` 始终无需鉴权。

## 可用工具

| 工具 | 必填参数 | 作用 |
| --- | --- | --- |
| `health` | 无 | 检查服务是否就绪。 |
| `version` | 无 | 查看服务、引擎和上游版本。 |
| `list_downloads` | 无 | 查询所有下载任务及当前状态。 |
| `get_download` | `id` | 查询单个任务、进度、分片、速度和错误。 |
| `create_download` | `url` | 创建任务。可选 `fileName`、`folder`、`connections`、`headers`、`cookies`、`referer`、`userAgent`、`proxy`、`speedLimit`、`checksum`、`hls`、`overwrite`、`startImmediately`。 |
| `start_download` | `id` | 开始排队或暂存的任务。 |
| `pause_download` | `id` | 暂停任务并保留已下载内容。 |
| `resume_download` | `id` | 恢复暂停或可恢复的任务。 |
| `set_download_connections` | `id`、`connections` | 将连接数调整为 1 到 256。 |
| `delete_download` | `id` | 删除任务。只有用户明确确认后才能设置 `deleteFile: true`。 |
| `list_history` | 无 | 查询已完成和已移除的历史记录，可选 `limit`，默认 100。 |
| `clear_history` | 无 | 清空所有历史记录，调用前必须询问确认。 |
| `list_directories` | 无 | 查询下载根目录下的文件夹，可选 `path`。 |
| `get_settings` | 无 | 查询服务器下载设置。 |
| `update_settings` | 无 | 修改服务器设置，只更新传入的字段。 |
| `get_event_stream` | 无 | 返回实时进度所需的 WebSocket 地址和事件类型。 |

## 推荐下载流程

1. 调用 `health`，新 MCP 会话再调用 `tools/list`。
2. 使用文件直链调用一次 `create_download`，并设置 `startImmediately: true`。
3. 保存返回的任务 `id`。使用 `get_download` 查询进度，或根据
   `get_event_stream` 返回的地址连接 WebSocket 接收推送。
4. 只有状态为 `COMPLETED` 时才报告成功，并返回 `path`。状态为
   `FAILED`、`CANCELED` 或 `PAUSED` 时，报告状态和 `error.code`。
5. 创建请求结果不确定时，先用 `list_downloads` 核对相同 URL 和保存位置，避免重复创建。
   未经确认不得删除已下载文件。

## REST 和 WebSocket 备用接口

每个 MCP 工具都对应 [api.md](api.md) 中的 REST 契约，包括
`GET /downloads`、`POST /downloads`、`GET /downloads/{id}`、
`POST /downloads/{id}/start`、`POST /downloads/{id}/pause`、
`POST /downloads/{id}/resume`、`PATCH /downloads/{id}/connections`、
`DELETE /downloads/{id}`、`GET/DELETE /history`、`GET /directories` 和
`GET/PUT /settings`。实时事件地址为 `WS /api/v1/events`。

MCP 工具结果同时在 `content` 中返回 JSON 文本，并在 `structuredContent`
中返回同一对象。工具失败时 `isError` 为 `true`，并保留
`TASK_NOT_FOUND`、`DOWNLOAD_DIRECTORY_NOT_FOUND`、`CHECKSUM_MISMATCH` 等 API 错误码。
