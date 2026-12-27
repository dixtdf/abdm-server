# abdm-server · 下载文件

```json
{"location":"http://127.0.0.1:6868"}
```

请使用 abdm-server 下载我提供的文件，并跟踪下载进度。文件保存在服务器上。
`location` 是服务地址，包含协议、IP 或域名及端口。使用仓库示例时，请替换为客户端可访问的地址。回环地址仅适用于同一主机或本地隧道。

1. 请求 `GET {location}/api/v1/health` 检查服务状态。此接口无需鉴权。
2. 将示例 URL 替换为我提供的 HTTP(S) 文件直链，只提交一次。若服务启用了令牌鉴权，后续 API 请求均需携带 HTTP 请求头 `Authorization: Bearer <ABDM_AUTH_TOKEN>`。请单独获取令牌，切勿将它放入 JSON 请求体的 `headers` 字段，该字段会转发给文件来源站点。

```http
POST {location}/api/v1/downloads
Content-Type: application/json

{"url":"https://example.org/file.zip","startImmediately":true}
```

3. 收到 HTTP 201 后保存任务 `id`。省略 `fileName` 和 `folder` 可自动命名并使用默认目录。保持禁止覆盖。
4. 每 3 秒查询一次 `GET {location}/api/v1/downloads/{id}`，设置等待时限。仅当 `state` 为 `COMPLETED` 时报告成功并返回 `path`。若状态为 `FAILED`、`CANCELED` 或 `PAUSED`，停止查询并报告状态及可用的 `error.code`。超时则返回任务 ID 和最后状态。

收到 HTTP 401 时检查 API 令牌。收到 409 或提交结果不确定时，先用 `GET {location}/api/v1/downloads` 核对直链和保存位置，避免重复提交。其他错误请报告 HTTP 状态码和 `error.code`。
