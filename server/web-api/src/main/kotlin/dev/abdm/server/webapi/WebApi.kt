package dev.abdm.server.webapi

import dev.abdm.server.engine.api.Connections
import dev.abdm.server.engine.api.DownloadEngine
import dev.abdm.server.engine.api.EngineError
import dev.abdm.server.engine.api.EngineErrorCode
import dev.abdm.server.engine.api.EngineEvent
import dev.abdm.server.engine.api.EngineException
import dev.abdm.server.engine.api.PathGuard
import dev.abdm.server.engine.api.ServerSettings
import dev.abdm.server.engine.api.SettingsRepository
import dev.abdm.server.engine.api.TaskRepository
import dev.abdm.server.engine.api.toEngineError
import dev.abdm.server.scheduler.DownloadScheduler
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import org.slf4j.LoggerFactory
import java.nio.file.Files

/**
 * REST + WebSocket surface.
 *
 * Everything a client needs is exposed here; no user facing sentence is ever
 * built on the server (see `docs/api.md`).
 */
class WebApi(
    private val engine: DownloadEngine,
    private val scheduler: DownloadScheduler,
    private val settings: SettingsRepository,
    private val tasks: TaskRepository,
    private val config: ApiConfig,
    private val scope: CoroutineScope,
) {

    data class ApiConfig(
        val version: String,
        val apiVersion: String = "v1",
        val startedAt: Long = System.currentTimeMillis(),
        val authMode: String = "none",
        val authToken: String? = null,
        val onSettingsChanged: suspend (ServerSettings) -> Unit = {},
    )

    private val log = LoggerFactory.getLogger(WebApi::class.java)
    private val json = Json {
        prettyPrint = false
        explicitNulls = false
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun install(app: Application) {
        app.install(ContentNegotiation) { json(json) }
        app.install(WebSockets)
        app.install(StatusPages) {
            exception<EngineException> { call, cause ->
                call.respond(cause.error.toStatus(), ErrorEnvelope(cause.error.toDto()))
            }
            exception<IllegalArgumentException> { call, cause ->
                call.respond(
                    HttpStatusCode.BadRequest,
                    ErrorEnvelope(ErrorDto(EngineErrorCode.INVALID_URL, emptyMap(), cause.message)),
                )
            }
            exception<Throwable> { call, cause ->
                log.error("unhandled api error on {}", call.request.path(), cause)
                val error = cause.toEngineError()
                call.respond(error.toStatus(), ErrorEnvelope(error.toDto()))
            }
        }
        if (config.authMode == "token") {
            log.info("API authentication enabled (AUTH_MODE=token)")
            app.intercept(ApplicationCallPipeline.Plugins) {
                val call = context
                val path = call.request.path()
                if (!path.startsWith("/api/") || path == "/api/v1/health") {
                    return@intercept
                }
                if (!call.authorized()) {
                    call.respond(
                        HttpStatusCode.Unauthorized,
                        ErrorEnvelope(ErrorDto(EngineErrorCode.UNAUTHORIZED)),
                    )
                    finish()
                }
            }
        } else {
            log.warn(
                "Authentication is disabled. Do not expose this service directly to the Internet.",
            )
        }
        app.routing {
            route("/api/v1") {
                health()
                version()
                settingsRoutes()
                directoryRoutes()
                downloadRoutes()
                historyRoutes()
                mcpRoute()
                eventStream()
            }
        }
    }

    // ------------------------------------------------------------------ routes

    private fun io.ktor.server.routing.Route.health() = get("/health") {
        call.respond(
            HealthDto(
                status = "ok",
                uptimeSeconds = (System.currentTimeMillis() - config.startedAt) / 1000,
                version = config.version,
                engine = engine.name,
            ),
        )
    }

    private fun io.ktor.server.routing.Route.version() = get("/version") {
        val descriptor = engine.descriptor
        call.respond(
            VersionDto(
                version = config.version,
                apiVersion = config.apiVersion,
                engine = descriptor.name,
                engineVersion = descriptor.version,
                engineVendor = descriptor.vendor,
                upstreamName = descriptor.upstreamName,
                upstreamVersion = descriptor.upstreamVersion,
                upstreamCommit = descriptor.upstreamCommit,
                capabilities = descriptor.capabilities.map { it.name }.sorted(),
                java = System.getProperty("java.version"),
                os = "${System.getProperty("os.name")} ${System.getProperty("os.version")}",
                startedAt = config.startedAt,
            ),
        )
    }

    private fun io.ktor.server.routing.Route.settingsRoutes() {
        get("/settings") {
            call.respond(settings.load().toDto())
        }
        put("/settings") {
            val updated = updateSettings(call.receive<SettingsPatchDto>())
            call.respond(updated.toDto())
        }
    }

    private fun io.ktor.server.routing.Route.directoryRoutes() = get("/directories") {
        val current = settings.load()
        val root = PathGuard.resolveRoot(current.downloadRoot)
        val requested = call.request.queryParameters["path"]?.takeIf { it.isNotBlank() } ?: current.defaultFolder
        val path = PathGuard.resolveWithin(root, requested)
        if (!Files.isDirectory(path)) {
            throw EngineException(
                EngineErrorCode.DOWNLOAD_DIRECTORY_NOT_FOUND,
                mapOf("path" to path.toString()),
            )
        }
        val children = Files.list(path).use { stream ->
            stream
                .filter { Files.isDirectory(it) }
                .sorted()
                .limit(500)
                .map { DirectoryEntryDto(name = it.fileName.toString(), path = it.toAbsolutePath().toString()) }
                .toList()
        }
        val parent = path.parent?.takeIf { it.startsWith(root) }?.toAbsolutePath()?.toString()
            ?: root.toAbsolutePath().toString().takeIf { path != root }
        call.respond(
            DirectoryListingDto(
                path = path.toAbsolutePath().toString(),
                parent = parent,
                directories = children,
            ),
        )
    }

    private fun io.ktor.server.routing.Route.downloadRoutes() {
        get("/downloads") {
            call.respond(listWithPositions())
        }
        post("/downloads") {
            val dto = call.receive<CreateDownloadDto>()
            val id = engine.create(dto.toRequest())
            if (dto.startImmediately) {
                scheduler.submit(id)
            } else {
                scheduler.hold(id)
            }
            val snapshot = engine.get(id)
                ?: throw EngineException(EngineErrorCode.TASK_NOT_FOUND, mapOf("id" to id))
            call.respond(
                HttpStatusCode.Created,
                snapshot.toDto(scheduler.positions()[id]),
            )
        }
        get("/downloads/{id}") {
            val snapshot = engine.get(call.requireId())
                ?: throw EngineException(EngineErrorCode.TASK_NOT_FOUND, mapOf("id" to call.requireId()))
            call.respond(snapshot.toDto(scheduler.positions()[snapshot.id]))
        }
        delete("/downloads/{id}") {
            val id = call.requireId()
            val deleteFile = call.request.queryParameters["deleteFile"]?.toBooleanStrictOrNull() ?: false
            engine.remove(id, deleteFile)
            call.respond(HttpStatusCode.NoContent)
        }
        post("/downloads/{id}/start") {
            val id = call.requireId()
            scheduler.submit(id)
            call.respond(requireSnapshot(id))
        }
        post("/downloads/{id}/pause") {
            val id = call.requireId()
            engine.pause(id)
            call.respond(requireSnapshot(id))
        }
        post("/downloads/{id}/resume") {
            val id = call.requireId()
            scheduler.submit(id)
            call.respond(requireSnapshot(id))
        }
        patch("/downloads/{id}/connections") {
            val id = call.requireId()
            val body = call.receive<ConnectionsDto>()
            engine.setConnections(id, body.connections)
            call.respond(requireSnapshot(id))
        }
    }

    private fun io.ktor.server.routing.Route.historyRoutes() {
        get("/history") {
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            call.respond(tasks.history(limit).map { it.toDto() })
        }
        delete("/history") {
            tasks.clearHistory()
            call.respond(HttpStatusCode.NoContent)
        }
    }

    /**
     * Stateless MCP Streamable HTTP endpoint. The same REST engine is exposed
     * as discoverable tools so an AI client can call tools/list and tools/call
     * without having to hard-code the REST route table.
     */
    private fun io.ktor.server.routing.Route.mcpRoute() = post("/mcp") {
        val request = runCatching { json.parseToJsonElement(call.receiveText()).jsonObject }
            .getOrElse { return@post call.respondText(mcpError(null, -32600, "Invalid JSON-RPC request"), ContentType.Application.Json) }
        val id = request["id"]
        val method = request["method"]?.jsonPrimitive?.content
            ?: return@post call.respondText(mcpError(id, -32600, "Missing JSON-RPC method"), ContentType.Application.Json)
        if (method.startsWith("notifications/")) {
            call.respond(HttpStatusCode.Accepted)
            return@post
        }
        val response = when (method) {
            "initialize" -> mcpResponse(id, mcpInitialize(request["params"]?.jsonObject))
            "tools/list" -> mcpResponse(id, buildJsonObject { put("tools", mcpTools()) })
            "tools/call" -> {
                val params = request["params"]?.jsonObject
                val name = params?.get("name")?.jsonPrimitive?.content
                if (name == null) {
                    mcpError(id, -32602, "tools/call requires params.name")
                } else {
                    val args = params["arguments"]?.jsonObject ?: buildJsonObject {}
                    runCatching { mcpResponse(id, mcpToolResult(name, args)) }
                        .getOrElse { mcpResponse(id, mcpToolError(it)) }
                }
            }
            else -> mcpError(id, -32601, "Method not found: $method")
        }
        call.respondText(response, ContentType.Application.Json)
    }

    private fun mcpInitialize(params: JsonObject?): JsonObject {
        val requested = params?.get("protocolVersion")?.jsonPrimitive?.content
        val protocol = if (requested in setOf("2025-06-18", "2025-03-26", "2024-11-05")) requested!! else "2025-03-26"
        return buildJsonObject {
            put("protocolVersion", protocol)
            putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
            putJsonObject("serverInfo") {
                put("name", "abdm-server")
                put("version", config.version)
            }
            put("instructions", "Call tools/list to discover the complete download, settings, history and directory tool set.")
        }
    }

    private fun mcpTools(): JsonArray = buildJsonArray {
        add(mcpTool("health", "Check whether the server is ready.", """{"type":"object","properties":{},"additionalProperties":false}"""))
        add(mcpTool("version", "Read server, engine and upstream version information.", """{"type":"object","properties":{},"additionalProperties":false}"""))
        add(mcpTool("list_downloads", "List every active, queued, completed or failed download.", """{"type":"object","properties":{},"additionalProperties":false}"""))
        add(mcpTool("get_download", "Read one download task, including progress, parts, speed and error.", """{"type":"object","properties":{"id":{"type":"string"}},"required":["id"],"additionalProperties":false}"""))
        add(mcpTool("create_download", "Create a download from a direct HTTP(S) URL and optionally start it.", """{"type":"object","properties":{"url":{"type":"string"},"fileName":{"type":"string"},"folder":{"type":"string"},"connections":{"type":"integer","minimum":1,"maximum":256},"headers":{"type":"object","additionalProperties":{"type":"string"}},"cookies":{"type":"string"},"referer":{"type":"string"},"userAgent":{"type":"string"},"proxy":{"type":"string"},"speedLimit":{"type":"integer","minimum":0},"checksum":{"type":"string"},"hls":{"type":"boolean"},"overwrite":{"type":"boolean"},"startImmediately":{"type":"boolean"}},"required":["url"],"additionalProperties":false}"""))
        add(mcpTool("start_download", "Start a queued or held download.", """{"type":"object","properties":{"id":{"type":"string"}},"required":["id"],"additionalProperties":false}"""))
        add(mcpTool("pause_download", "Pause a running download while preserving partial data.", """{"type":"object","properties":{"id":{"type":"string"}},"required":["id"],"additionalProperties":false}"""))
        add(mcpTool("resume_download", "Resume a paused or recoverable download.", """{"type":"object","properties":{"id":{"type":"string"}},"required":["id"],"additionalProperties":false}"""))
        add(mcpTool("set_download_connections", "Change the connection count for a download.", """{"type":"object","properties":{"id":{"type":"string"},"connections":{"type":"integer","minimum":1,"maximum":256}},"required":["id","connections"],"additionalProperties":false}"""))
        add(mcpTool("delete_download", "Remove a download task. Set deleteFile true only when the user explicitly asks to delete the downloaded file.", """{"type":"object","properties":{"id":{"type":"string"},"deleteFile":{"type":"boolean","default":false}},"required":["id"],"additionalProperties":false}"""))
        add(mcpTool("list_history", "List completed and removed download history.", """{"type":"object","properties":{"limit":{"type":"integer","minimum":1,"maximum":1000,"default":100}},"additionalProperties":false}"""))
        add(mcpTool("clear_history", "Clear all download history. Confirm with the user before calling this destructive operation.", """{"type":"object","properties":{},"additionalProperties":false}"""))
        add(mcpTool("list_directories", "List folders below the configured download root.", """{"type":"object","properties":{"path":{"type":"string"}},"additionalProperties":false}"""))
        add(mcpTool("get_settings", "Read server download settings and authentication mode.", """{"type":"object","properties":{},"additionalProperties":false}"""))
        add(mcpTool("update_settings", "Update server download settings. Only supplied fields change.", """{"type":"object","properties":{"downloadRoot":{"type":"string"},"defaultFolder":{"type":"string"},"defaultConnections":{"type":"integer","minimum":1,"maximum":256},"maxConcurrentDownloads":{"type":"integer","minimum":1,"maximum":32},"globalSpeedLimit":{"type":"integer","minimum":0},"resumeOnStartup":{"type":"boolean"},"progressIntervalMs":{"type":"integer","minimum":100,"maximum":5000}},"additionalProperties":false}"""))
        add(mcpTool("get_event_stream", "Return the WebSocket endpoint and event types for live progress updates.", """{"type":"object","properties":{},"additionalProperties":false}"""))
    }

    private fun mcpTool(name: String, description: String, schema: String): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        put("inputSchema", json.parseToJsonElement(schema))
    }

    private suspend fun mcpToolResult(name: String, args: JsonObject): JsonObject {
        val result: JsonElement = when (name) {
            "health" -> buildJsonObject {
                put("status", "ok")
                put("uptimeSeconds", (System.currentTimeMillis() - config.startedAt) / 1000)
                put("version", config.version)
                put("engine", engine.name)
            }
            "version" -> json.encodeToJsonElement(VersionDto.serializer(), versionDto()).jsonObject
            "list_downloads" -> json.encodeToJsonElement(ListSerializer(TaskDto.serializer()), listWithPositions())
            "get_download" -> requireSnapshot(args.requiredString("id")).let { json.encodeToJsonElement(TaskDto.serializer(), it) }
            "create_download" -> {
                val dto = json.decodeFromJsonElement(CreateDownloadDto.serializer(), args)
                val id = engine.create(dto.toRequest())
                if (dto.startImmediately) scheduler.submit(id) else scheduler.hold(id)
                requireSnapshot(id).let { json.encodeToJsonElement(TaskDto.serializer(), it) }
            }
            "start_download" -> scheduler.submit(args.requiredString("id")).let { requireSnapshot(args.requiredString("id")) }.let { json.encodeToJsonElement(TaskDto.serializer(), it) }
            "pause_download" -> engine.pause(args.requiredString("id")).let { requireSnapshot(args.requiredString("id")) }.let { json.encodeToJsonElement(TaskDto.serializer(), it) }
            "resume_download" -> scheduler.submit(args.requiredString("id")).let { requireSnapshot(args.requiredString("id")) }.let { json.encodeToJsonElement(TaskDto.serializer(), it) }
            "set_download_connections" -> engine.setConnections(args.requiredString("id"), args.requiredInt("connections")).let { requireSnapshot(args.requiredString("id")) }.let { json.encodeToJsonElement(TaskDto.serializer(), it) }
            "delete_download" -> {
                val id = args.requiredString("id")
                engine.remove(id, args["deleteFile"]?.jsonPrimitive?.booleanOrNull ?: false)
                buildJsonObject { put("deleted", true); put("id", id) }
            }
            "list_history" -> json.encodeToJsonElement(ListSerializer(HistoryDto.serializer()), tasks.history((args["limit"]?.jsonPrimitive?.intOrNull ?: 100).coerceIn(1, 1000)).map { it.toDto() })
            "clear_history" -> { tasks.clearHistory(); buildJsonObject { put("cleared", true) } }
            "list_directories" -> directoryListing(args["path"]?.jsonPrimitive?.contentOrNull).let { json.encodeToJsonElement(DirectoryListingDto.serializer(), it) }
            "get_settings" -> json.encodeToJsonElement(SettingsDto.serializer(), settings.load().toDto())
            "update_settings" -> updateSettings(json.decodeFromJsonElement(SettingsPatchDto.serializer(), args)).let { json.encodeToJsonElement(SettingsDto.serializer(), it.toDto()) }
            "get_event_stream" -> buildJsonObject {
                put("transport", "websocket")
                put("path", "/api/v1/events")
                put("authentication", "Use Authorization: Bearer <token> or ?token=<token> when AUTH_MODE=token.")
                putJsonArray("eventTypes") { listOf("hello", "download.added", "download.progress", "download.parts", "download.state", "download.connections", "download.removed", "pong").forEach { add(JsonPrimitive(it)) } }
            }
            else -> throw IllegalArgumentException("Unknown MCP tool: $name")
        }
        return buildJsonObject {
            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", json.encodeToString(JsonElement.serializer(), result)) }) }
            put("structuredContent", result)
            put("isError", false)
        }
    }

    private fun versionDto(): VersionDto {
        val descriptor = engine.descriptor
        return VersionDto(
            version = config.version,
            apiVersion = config.apiVersion,
            engine = descriptor.name,
            engineVersion = descriptor.version,
            engineVendor = descriptor.vendor,
            upstreamName = descriptor.upstreamName,
            upstreamVersion = descriptor.upstreamVersion,
            upstreamCommit = descriptor.upstreamCommit,
            capabilities = descriptor.capabilities.map { it.name }.sorted(),
            java = System.getProperty("java.version"),
            os = "${System.getProperty("os.name")} ${System.getProperty("os.version")}",
            startedAt = config.startedAt,
        )
    }

    private suspend fun updateSettings(patch: SettingsPatchDto): ServerSettings {
        val current = settings.load()
        val updated = current.copy(
            downloadRoot = patch.downloadRoot?.takeIf { it.isNotBlank() } ?: current.downloadRoot,
            defaultFolder = patch.defaultFolder?.takeIf { it.isNotBlank() } ?: current.defaultFolder,
            defaultConnections = patch.defaultConnections?.let { Connections.coerce(it) } ?: current.defaultConnections,
            maxConcurrentDownloads = patch.maxConcurrentDownloads?.coerceIn(1, 32) ?: current.maxConcurrentDownloads,
            globalSpeedLimit = patch.globalSpeedLimit?.coerceAtLeast(0) ?: current.globalSpeedLimit,
            resumeOnStartup = patch.resumeOnStartup ?: current.resumeOnStartup,
            progressIntervalMs = patch.progressIntervalMs?.coerceIn(100, 5_000) ?: current.progressIntervalMs,
        )
        val root = PathGuard.resolveRoot(updated.downloadRoot)
        if (!Files.isDirectory(root)) {
            throw EngineException(
                EngineErrorCode.DOWNLOAD_DIRECTORY_NOT_FOUND,
                mapOf("path" to root.toString()),
            )
        }
        settings.save(updated)
        config.onSettingsChanged(updated)
        scheduler.refresh()
        return updated
    }

    private suspend fun directoryListing(requested: String?): DirectoryListingDto {
        val current = settings.load()
        val root = PathGuard.resolveRoot(current.downloadRoot)
        val path = PathGuard.resolveWithin(root, requested?.takeIf { it.isNotBlank() } ?: current.defaultFolder)
        if (!Files.isDirectory(path)) {
            throw EngineException(
                EngineErrorCode.DOWNLOAD_DIRECTORY_NOT_FOUND,
                mapOf("path" to path.toString()),
            )
        }
        val children = Files.list(path).use { stream ->
            stream.filter { Files.isDirectory(it) }.sorted().limit(500)
                .map { DirectoryEntryDto(name = it.fileName.toString(), path = it.toAbsolutePath().toString()) }
                .toList()
        }
        val parent = path.parent?.takeIf { it.startsWith(root) }?.toAbsolutePath()?.toString()
            ?: root.toAbsolutePath().toString().takeIf { path != root }
        return DirectoryListingDto(path.toAbsolutePath().toString(), parent, children)
    }

    private fun JsonObject.requiredString(name: String): String = this[name]?.jsonPrimitive?.contentOrNull
        ?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("Missing required argument: $name")

    private fun JsonObject.requiredInt(name: String): Int = this[name]?.jsonPrimitive?.intOrNull
        ?: throw IllegalArgumentException("Missing required integer argument: $name")

    private fun mcpResponse(id: JsonElement?, result: JsonObject): String = json.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            put("result", result)
        },
    )

    private fun mcpError(id: JsonElement?, code: Int, message: String): String = json.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        },
    )

    private fun mcpToolError(cause: Throwable): JsonObject {
        val error = when (cause) {
            is EngineException -> buildJsonObject {
                putJsonObject("error") { put("code", cause.error.code); put("detail", cause.error.detail ?: "") }
            }
            else -> buildJsonObject { putJsonObject("error") { put("code", EngineErrorCode.INTERNAL); put("detail", cause.message ?: "MCP tool failed") } }
        }
        return buildJsonObject {
            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", json.encodeToString(JsonElement.serializer(), error)) }) }
            put("structuredContent", error)
            put("isError", true)
        }
    }

    private fun io.ktor.server.routing.Route.eventStream() = webSocket("/events") {
        if (config.authMode == "token" && !webSocketAuthorized()) {
            outgoing.send(Frame.Close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized")))
            return@webSocket
        }
        val descriptor = engine.descriptor
        val hello = EventEnvelope(
            type = "hello",
            server = ServerHelloDto(version = config.version, engine = descriptor.name, apiVersion = config.apiVersion),
            tasks = listWithPositions(),
        )
        send(Frame.Text(json.encodeToString(EventEnvelope.serializer(), hello)))

        val forwarder = scope.launch {
            engine.events().collect { event ->
                val envelope = event.toEnvelope() ?: return@collect
                try {
                    send(Frame.Text(json.encodeToString(EventEnvelope.serializer(), envelope)))
                } catch (_: Throwable) {
                    // The client may close the socket while an event is being forwarded.
                }
            }
        }
        try {
            for (frame in incoming) {
                if (frame is Frame.Text && frame.readText().contains("\"ping\"")) {
                    send(Frame.Text("""{"type":"pong"}"""))
                }
            }
        } catch (_: ClosedReceiveChannelException) {
            // client went away
        } finally {
            forwarder.cancel()
        }
    }

    // ------------------------------------------------------------------ helpers

    private suspend fun listWithPositions(): List<TaskDto> {
        val positions = scheduler.positions()
        return engine.list().map { it.toDto(positions[it.id]) }
    }

    private suspend fun requireSnapshot(id: String): TaskDto {
        val snapshot = engine.get(id) ?: throw EngineException(EngineErrorCode.TASK_NOT_FOUND, mapOf("id" to id))
        return snapshot.toDto(scheduler.positions()[id])
    }

    private fun EngineEvent.toEnvelope(): EventEnvelope? = when (this) {
        is EngineEvent.Added -> EventEnvelope(type = "download.added", taskId = taskId, task = task.toDto())
        is EngineEvent.Progress -> EventEnvelope(type = "download.progress", taskId = taskId, progress = progress.toDto())
        is EngineEvent.PartsUpdated -> EventEnvelope(
            type = "download.parts",
            taskId = taskId,
            parts = parts.map { it.toDto() },
        )
        is EngineEvent.StateChanged -> EventEnvelope(
            type = "download.state",
            taskId = taskId,
            task = task.toDto(),
            previous = previous.name,
            state = task.state.name,
            error = error?.toDto(),
        )
        is EngineEvent.ConnectionsChanged -> EventEnvelope(
            type = "download.connections",
            taskId = taskId,
            task = task.toDto(),
            requested = requested,
            active = active,
        )
        is EngineEvent.Removed -> EventEnvelope(
            type = "download.removed",
            taskId = taskId,
            deletedFile = deletedFile,
        )
    }

    private fun ApplicationCall.requireId(): String = parameters["id"]?.takeIf { it.isNotBlank() }
        ?: throw EngineException(EngineErrorCode.TASK_NOT_FOUND, mapOf("id" to ""))

    private fun ApplicationCall.authorized(): Boolean {
        val header = request.headers["Authorization"] ?: return false
        val token = config.authToken ?: return false
        return header.equals("Bearer $token", ignoreCase = true)
    }

    private fun DefaultWebSocketServerSession.webSocketAuthorized(): Boolean {
        val token = config.authToken ?: return false
        val queryToken = call.request.queryParameters["token"]
        if (queryToken == token) return true
        val header = call.request.headers["Authorization"] ?: return false
        return header.equals("Bearer $token", ignoreCase = true)
    }

    private fun EngineError.toStatus(): HttpStatusCode = when (code) {
        EngineErrorCode.INVALID_URL,
        EngineErrorCode.UNSUPPORTED_SCHEME,
        EngineErrorCode.INVALID_CONNECTION_COUNT,
        -> HttpStatusCode.BadRequest

        EngineErrorCode.TASK_NOT_FOUND,
        EngineErrorCode.DOWNLOAD_DIRECTORY_NOT_FOUND,
        EngineErrorCode.PATH_OUTSIDE_DOWNLOAD_ROOT,
        -> HttpStatusCode.NotFound

        EngineErrorCode.TASK_ALREADY_EXISTS -> HttpStatusCode.Conflict

        EngineErrorCode.UNSUPPORTED_OPERATION,
        EngineErrorCode.ENGINE_UNAVAILABLE,
        -> HttpStatusCode.NotImplemented

        EngineErrorCode.DISK_FULL -> HttpStatusCode.InsufficientStorage

        else -> HttpStatusCode.InternalServerError
    }
}
