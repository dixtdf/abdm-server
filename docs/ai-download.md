# abdm-server · Download a file

```json
{"location":"http://127.0.0.1:6868"}
```

Use abdm-server to download the file I provide and track its progress.
Use `location` as the server origin (scheme, IP or hostname, and port).
When using the repository example, replace it with the address reachable from
your client. Loopback works only on the same host or through a local tunnel.
Files are saved on the server.

1. Check `GET {location}/api/v1/health`. This route is public.
2. Send the following request once, replacing the example URL with the direct
   HTTP(S) file URL. In token mode, set the HTTP header
   `Authorization: Bearer <ABDM_AUTH_TOKEN>` on every API request after health.
   Obtain the token separately. Never put it in the JSON body's `headers`
   object, which is forwarded to the download source.

```http
POST {location}/api/v1/downloads
Content-Type: application/json

{"url":"https://example.org/file.zip","startImmediately":true}
```

3. HTTP 201 returns a task. Save its `id`. Omit `fileName` and `folder` for
   automatic naming and the server's default directory. Keep overwrite off.
4. Poll `GET {location}/api/v1/downloads/{id}` every 3 seconds with a time
   limit. Report success only when `state` is `COMPLETED`, then return `path`.
   Stop on `FAILED`, `CANCELED` or `PAUSED` and report the state and any
   `error.code`. On timeout, return the task ID and last known state.

On HTTP 401 check the API token. On 409 or an uncertain POST result, check
`GET {location}/api/v1/downloads` for a matching URL and destination before
retrying. For other HTTP errors, report the status and `error.code`.
