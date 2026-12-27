package app.gamenative.mcp

import android.content.Context
import android.os.Build
import com.winlator.container.Container
import com.winlator.container.ContainerManager
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.LinkedHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.round

/**
 * Lightweight embedded MCP (JSON-RPC 2.0) HTTP server bound strictly to 127.0.0.1:18492.
 *
 * Access from PC via:
 *   adb forward tcp:18492 tcp:18492
 *   adb shell cat /sdcard/Android/data/app.gamenative/files/mcp_token.txt
 */
object EmbeddedMcpServer {
    const val HOST = "127.0.0.1"
    const val PORT = 18492
    private const val PROTOCOL_VERSION = "2024-11-05"
    private const val TOKEN_FILE = "mcp_token.txt"
    private const val TAG = "EmbeddedMcp"

    private val started = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "gn-mcp-worker").apply { isDaemon = true }
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var authToken: String = ""

    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        appContext = context.applicationContext
        authToken = loadOrCreateToken(context.applicationContext)

        Thread({
            try {
                val server = ServerSocket(PORT, 16, InetAddress.getByName(HOST))
                Timber.tag(TAG).i("Embedded MCP listening on http://$HOST:$PORT/mcp")
                while (true) {
                    val socket = server.accept()
                    executor.execute { handleClient(socket) }
                }
            } catch (t: Throwable) {
                started.set(false)
                Timber.tag(TAG).e(t, "Embedded MCP server stopped")
            }
        }, "gn-mcp-accept").apply { isDaemon = true }.start()
    }

    private fun loadOrCreateToken(context: Context): String {
        val extDir = context.getExternalFilesDir(null)
        val tokenFile = File(extDir ?: context.filesDir, TOKEN_FILE)
        try {
            if (tokenFile.exists()) {
                val existing = tokenFile.readText(Charsets.UTF_8).trim()
                if (existing.length >= 16) return existing
            }
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            val generated = bytes.joinToString("") { "%02x".format(it) }
            tokenFile.parentFile?.mkdirs()
            tokenFile.writeText(generated, Charsets.UTF_8)
            return generated
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed to persist MCP token; using ephemeral token")
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 15_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            val headerBytes = readUntilDoubleCrlf(input) ?: return
            val headerText = headerBytes.toString(Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return

            val reqLine = lines[0].split(" ")
            if (reqLine.size < 2) return
            val method = reqLine[0].uppercase()
            val path = reqLine[1].substringBefore("?")

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            if (method == "GET" && path == "/health") {
                val body = JSONObject()
                    .put("ok", true)
                    .put("server", "gamenative-embedded-mcp")
                    .put("version", "1.0.0")
                    .put("port", PORT)
                writeHttp(output, 200, "OK", body.toString())
                return
            }

            if (method != "POST" || path != "/mcp") {
                writeHttp(output, 404, "Not Found", JSONObject().put("error", "Not found").toString())
                return
            }

            val auth = headers["authorization"].orEmpty()
            val expected = "Bearer $authToken"
            if (!constantTimeEquals(auth, expected)) {
                writeHttp(output, 401, "Unauthorized", JSONObject().put("error", "Invalid bearer token").toString())
                return
            }

            val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLen <= 0 || contentLen > 2 * 1024 * 1024) {
                writeHttp(output, 400, "Bad Request", JSONObject().put("error", "Invalid Content-Length").toString())
                return
            }

            val bodyBuf = ByteArray(contentLen)
            var readTotal = 0
            while (readTotal < contentLen) {
                val n = input.read(bodyBuf, readTotal, contentLen - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            val bodyStr = String(bodyBuf, 0, readTotal, Charsets.UTF_8)
            val responseJson = handleRpc(bodyStr)
            if (responseJson == null) {
                writeHttp(output, 202, "Accepted", "")
            } else {
                writeHttp(output, 200, "OK", responseJson)
            }
        }
    }

    private fun readUntilDoubleCrlf(input: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var matched = 0
        val target = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (baos.size() < 32 * 1024) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            if (b.toByte() == target[matched]) {
                matched++
                if (matched == target.size) return baos.toByteArray()
            } else {
                matched = if (b.toByte() == target[0]) 1 else 0
            }
        }
        return null
    }

    private fun writeHttp(output: java.io.OutputStream, code: Int, reason: String, body: String) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(code).append(" ").append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
        output.flush()
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    private fun handleRpc(body: String): String? {
        val req = try {
            JSONObject(body)
        } catch (e: Throwable) {
            return rpcError(JSONObject.NULL, -32700, "Parse error: ${e.message}")
        }
        val id = if (req.has("id")) req.get("id") else null
        val method = req.optString("method", "")
        val params = req.optJSONObject("params") ?: JSONObject()

        return when (method) {
            "initialize" -> rpcResult(
                id ?: JSONObject.NULL,
                JSONObject()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", "gamenative-embedded-mcp")
                            .put("version", "1.0.0"),
                    ),
            )
            "notifications/initialized", "initialized" -> null
            "ping" -> rpcResult(id ?: JSONObject.NULL, JSONObject())
            "tools/list" -> rpcResult(id ?: JSONObject.NULL, JSONObject().put("tools", buildToolsList()))
            "tools/call" -> {
                val name = params.optString("name", "")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                try {
                    val result = callTool(name, args)
                    val content = JSONArray().put(
                        JSONObject()
                            .put("type", "text")
                            .put("text", result.toString(2)),
                    )
                    rpcResult(id ?: JSONObject.NULL, JSONObject().put("content", content))
                } catch (t: Throwable) {
                    val content = JSONArray().put(
                        JSONObject()
                            .put("type", "text")
                            .put("text", t.message ?: t.javaClass.simpleName),
                    )
                    rpcResult(id ?: JSONObject.NULL, JSONObject().put("isError", true).put("content", content))
                }
            }
            else -> if (id != null) rpcError(id, -32601, "Method not found: $method") else null
        }
    }

    private fun rpcResult(id: Any, result: JSONObject): String =
        JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString()

    private fun rpcError(id: Any, code: Int, message: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))
            .toString()

    private fun ctx(): Context = appContext ?: throw IllegalStateException("Context not initialized")

    private fun findContainer(mgr: ContainerManager, args: JSONObject): Container {
        val id = args.optString("id", "").trim()
        val name = args.optString("name", "").trim()
        if (id.isNotEmpty()) {
            val byId = mgr.getContainerById(id)
            if (byId != null) return byId
        }
        if (name.isNotEmpty()) {
            val lower = name.lowercase()
            mgr.containers.firstOrNull { (it.name ?: "").lowercase() == lower }?.let { return it }
            mgr.containers.firstOrNull { (it.name ?: "").lowercase().contains(lower) }?.let { return it }
        }
        throw IllegalArgumentException("Container not found (id='$id', name='$name')")
    }

    private fun parseSpaceEnv(raw: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        raw.trim().split(Regex("\\s+")).forEach { token ->
            val eq = token.indexOf('=')
            if (eq > 0) {
                map[token.substring(0, eq)] = token.substring(eq + 1)
            }
        }
        return map
    }

    private fun formatSpaceEnv(map: LinkedHashMap<String, String>): String =
        map.entries.joinToString(" ") { "${it.key}=${it.value}" }

    private fun parseCommaKv(raw: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        raw.split(",").forEach { part ->
            val eq = part.indexOf('=')
            if (eq > 0) {
                map[part.substring(0, eq).trim()] = part.substring(eq + 1)
            }
        }
        return map
    }

    private fun formatCommaKv(map: LinkedHashMap<String, String>): String =
        map.entries.joinToString(",") { "${it.key}=${it.value}" }

    private fun updateContainerJson(container: Container, mutator: (JSONObject) -> Unit): JSONObject {
        val obj = JSONObject(container.containerJson)
        mutator(obj)
        container.loadData(obj)
        val ok = container.saveDataChecked()
        if (!ok) throw IllegalStateException("container.saveDataChecked() returned false for ${container.id}")
        return JSONObject(container.containerJson)
    }

    private fun callTool(name: String, args: JSONObject): JSONObject = when (name) {
        "device_info" -> {
            val rt = Runtime.getRuntime()
            val dm = ctx().resources.displayMetrics
            val cores = JSONArray()
            for (i in 0 until rt.availableProcessors()) {
                val f = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                cores.put(if (f.exists()) f.readText().trim().toIntOrNull() ?: 0 else 0)
            }
            JSONObject()
                .put("model", Build.MODEL)
                .put("device", Build.DEVICE)
                .put("manufacturer", Build.MANUFACTURER)
                .put("android", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("screen", "${dm.widthPixels}x${dm.heightPixels}")
                .put("cpu_cores", rt.availableProcessors())
                .put("cpu_max_freq_khz", cores)
                .put("mcp_port", PORT)
        }
        "list_containers" -> {
            val mgr = ContainerManager(ctx())
            val arr = JSONArray()
            for (c in mgr.containers) {
                val raw = try {
                    JSONObject(c.containerJson)
                } catch (_: Throwable) {
                    JSONObject()
                }
                arr.put(
                    JSONObject()
                        .put("id", c.id)
                        .put("name", raw.optString("name", c.name ?: ""))
                        .put("screenSize", raw.optString("screenSize", ""))
                        .put("displayServer", raw.optString("displayServer", ""))
                        .put("graphicsDriverVersion", raw.optString("graphicsDriverVersion", ""))
                        .put("dxwrapper", raw.optString("dxwrapper", ""))
                        .put("emulator", raw.optString("emulator", ""))
                        .put("fexcorePreset", raw.optString("fexcorePreset", ""))
                        .put("cpuList", raw.optString("cpuList", ""))
                        .put("executablePath", raw.optString("executablePath", "")),
                )
            }
            JSONObject().put("count", arr.length()).put("containers", arr)
        }
        "get_container" -> {
            val mgr = ContainerManager(ctx())
            val c = findContainer(mgr, args)
            JSONObject(c.containerJson)
        }
        "patch_container" -> {
            val mgr = ContainerManager(ctx())
            val c = findContainer(mgr, args)
            val patch = args.getJSONObject("patch")
            val updated = updateContainerJson(c) { obj ->
                val keys = patch.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    obj.put(k, patch.get(k))
                }
            }
            JSONObject().put("saved", true).put("id", c.id).put("container", updated)
        }
        "set_env_var" -> {
            val mgr = ContainerManager(ctx())
            val c = findContainer(mgr, args)
            val key = args.getString("key").trim()
            val value = args.getString("value")
            val updated = updateContainerJson(c) { obj ->
                val map = parseSpaceEnv(obj.optString("envVars", ""))
                map[key] = value
                obj.put("envVars", formatSpaceEnv(map))
            }
            JSONObject().put("saved", true).put("key", key).put("value", value).put("envVars", updated.optString("envVars"))
        }
        "delete_env_var" -> {
            val mgr = ContainerManager(ctx())
            val c = findContainer(mgr, args)
            val key = args.getString("key").trim()
            var removed = false
            val updated = updateContainerJson(c) { obj ->
                val map = parseSpaceEnv(obj.optString("envVars", ""))
                removed = map.remove(key) != null
                obj.put("envVars", formatSpaceEnv(map))
            }
            JSONObject().put("saved", true).put("key", key).put("removed", removed).put("envVars", updated.optString("envVars"))
        }
        "patch_dxwrapper_config" -> {
            val mgr = ContainerManager(ctx())
            val c = findContainer(mgr, args)
            val patch = args.getJSONObject("patch")
            val updated = updateContainerJson(c) { obj ->
                val map = parseCommaKv(obj.optString("dxwrapperConfig", ""))
                val keys = patch.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = patch.get(k).toString()
                }
                obj.put("dxwrapperConfig", formatCommaKv(map))
            }
            JSONObject().put("saved", true).put("dxwrapperConfig", updated.optString("dxwrapperConfig"))
        }
        "patch_graphics_driver_config" -> {
            val mgr = ContainerManager(ctx())
            val c = findContainer(mgr, args)
            val patch = args.getJSONObject("patch")
            val updated = updateContainerJson(c) { obj ->
                val map = parseCommaKv(obj.optString("graphicsDriverConfig", ""))
                val keys = patch.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = patch.get(k).toString()
                }
                obj.put("graphicsDriverConfig", formatCommaKv(map))
            }
            JSONObject().put("saved", true).put("graphicsDriverConfig", updated.optString("graphicsDriverConfig"))
        }
        "list_metrics" -> {
            val dir = File(ctx().getExternalFilesDir(null), "powercontrol")
            val files = dir.listFiles { f -> f.isFile && f.name.startsWith("metrics-") && f.name.endsWith(".jsonl") }
                ?.sortedByDescending { it.lastModified() }
                ?: emptyList()
            val arr = JSONArray()
            for (f in files) {
                arr.put(
                    JSONObject()
                        .put("name", f.name)
                        .put("path", f.absolutePath)
                        .put("size_bytes", f.length())
                        .put("last_modified_ms", f.lastModified()),
                )
            }
            JSONObject().put("dir", dir.absolutePath).put("files", arr)
        }
        "get_metrics" -> {
            val dir = File(ctx().getExternalFilesDir(null), "powercontrol")
            val fileName = args.optString("file", "").trim()
            val file = if (fileName.isNotEmpty()) {
                val direct = File(fileName)
                if (direct.isFile) direct else File(dir, fileName)
            } else {
                dir.listFiles { f -> f.isFile && f.name.startsWith("metrics-") && f.name.endsWith(".jsonl") }
                    ?.maxByOrNull { it.lastModified() }
            } ?: throw IllegalStateException("No metrics file found")
            analyzeMetrics(file)
        }
        "list_wine_logs" -> {
            val dir = File(ctx().getExternalFilesDir(null), "wine_logs")
            val files = dir.listFiles { f -> f.isFile }?.sortedByDescending { it.lastModified() } ?: emptyList()
            val arr = JSONArray()
            for (f in files) {
                arr.put(JSONObject().put("name", f.name).put("size_bytes", f.length()).put("last_modified_ms", f.lastModified()))
            }
            JSONObject().put("dir", dir.absolutePath).put("files", arr)
        }
        "tail_wine_log" -> {
            val dir = File(ctx().getExternalFilesDir(null), "wine_logs")
            val nameArg = args.optString("name", "").trim()
            val limit = args.optInt("lines", 120).coerceIn(1, 2000)
            val grep = args.optString("grep", "").trim().lowercase()
            val file = if (nameArg.isNotEmpty()) File(dir, nameArg) else dir.listFiles { f -> f.isFile }?.maxByOrNull { it.lastModified() }
                ?: throw IllegalStateException("No wine logs found")
            val allLines = file.readLines(Charsets.UTF_8)
            val filtered = if (grep.isNotEmpty()) allLines.filter { it.lowercase().contains(grep) } else allLines
            val tail = filtered.takeLast(limit)
            JSONObject()
                .put("file", file.name)
                .put("matched_lines", filtered.size)
                .put("content", tail.joinToString("\n"))
        }
        else -> throw IllegalArgumentException("Unknown tool: $name")
    }

    private fun analyzeMetrics(file: File): JSONObject {
        val rows = ArrayList<JSONObject>()
        file.forEachLine(Charsets.UTF_8) { line ->
            val t = line.trim()
            if (t.isNotEmpty()) {
                try {
                    rows.add(JSONObject(t))
                } catch (_: Throwable) {
                }
            }
        }
        if (rows.isEmpty()) return JSONObject().put("file", file.name).put("total_samples", 0)
        val t0 = rows.first().optLong("timestampMs", 0L)
        val durationSec = round((rows.last().optLong("timestampMs", t0) - t0) / 100.0) / 10.0
        val active = rows.filter { it.optDouble("fps", 0.0) > 0.0 && it.optInt("totalFrameCount", 0) > 0 }
        if (active.isEmpty()) {
            return JSONObject().put("file", file.name).put("duration_sec", durationSec).put("active_samples", 0)
        }
        val fps = active.map { it.optDouble("fps", 0.0) }.sorted()
        val p50 = active.map { it.optDouble("frameTimeP50Ms", 0.0) }.sorted()
        val p95 = active.map { it.optDouble("frameTimeP95Ms", 0.0) }.sorted()
        val mx = active.maxOf { it.optDouble("frameTimeMaxMs", 0.0) }
        val slow = active.sumOf { it.optInt("slowFrameCount", 0) }
        val total = active.sumOf { it.optInt("totalFrameCount", 0) }
        val cpu = active.filter { !it.isNull("cpuUsagePercent") }.map { it.optDouble("cpuUsagePercent") }
        val gpu = active.filter { !it.isNull("gpuUsagePercent") }.map { it.optDouble("gpuUsagePercent") }
        val ct = active.filter { !it.isNull("cpuTempC") }.map { it.optInt("cpuTempC") }
        val gt = active.filter { !it.isNull("gpuTempC") }.map { it.optInt("gpuTempC") }

        fun med(list: List<Double>): Double = if (list.isEmpty()) 0.0 else list[list.size / 2]
        fun r1(v: Double): Double = round(v * 10.0) / 10.0
        fun r2(v: Double): Double = round(v * 100.0) / 100.0

        return JSONObject()
            .put("file", file.name)
            .put("duration_sec", durationSec)
            .put("active_samples", active.size)
            .put(
                "fps",
                JSONObject()
                    .put("min", r1(fps.first()))
                    .put("p10", r1(fps[max(0, (fps.size * 0.1).toInt() - 1)]))
                    .put("median", r1(med(fps)))
                    .put("avg", r1(fps.average()))
                    .put("max", r1(fps.last())),
            )
            .put(
                "frame_time_ms",
                JSONObject()
                    .put("p50_median", r2(med(p50)))
                    .put("p95_median", r2(med(p95)))
                    .put("max_worst", r2(mx)),
            )
            .put("slow_frames", JSONObject().put("count", slow).put("total", total).put("percent", if (total > 0) r2(100.0 * slow / total) else 0.0))
            .put("cpu_avg_pct", if (cpu.isNotEmpty()) round(cpu.average()).toInt() else JSONObject.NULL)
            .put("gpu_avg_pct", if (gpu.isNotEmpty()) round(gpu.average()).toInt() else JSONObject.NULL)
            .put("cpu_temp_max_c", if (ct.isNotEmpty()) ct.max() else JSONObject.NULL)
            .put("gpu_temp_max_c", if (gt.isNotEmpty()) gt.max() else JSONObject.NULL)
    }

    private fun toolDef(name: String, desc: String, properties: JSONObject = JSONObject(), required: List<String> = emptyList()): JSONObject {
        val schema = JSONObject().put("type", "object").put("properties", properties)
        if (required.isNotEmpty()) schema.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", desc).put("inputSchema", schema)
    }

    private fun buildToolsList(): JSONArray = JSONArray()
        .put(toolDef("device_info", "Get device model, Android version, screen size, and CPU max frequencies."))
        .put(toolDef("list_containers", "List all GameNative containers directly from storage (no UI needed)."))
        .put(
            toolDef(
                "get_container",
                "Read full JSON config for a container by id or name substring.",
                JSONObject().put("id", JSONObject().put("type", "string")).put("name", JSONObject().put("type", "string")),
            ),
        )
        .put(
            toolDef(
                "patch_container",
                "Merge JSON fields into a container config and save immediately.",
                JSONObject()
                    .put("id", JSONObject().put("type", "string"))
                    .put("name", JSONObject().put("type", "string"))
                    .put("patch", JSONObject().put("type", "object")),
                listOf("patch"),
            ),
        )
        .put(
            toolDef(
                "set_env_var",
                "Set or add an environment variable inside a container's envVars string.",
                JSONObject()
                    .put("id", JSONObject().put("type", "string"))
                    .put("name", JSONObject().put("type", "string"))
                    .put("key", JSONObject().put("type", "string"))
                    .put("value", JSONObject().put("type", "string")),
                listOf("key", "value"),
            ),
        )
        .put(
            toolDef(
                "delete_env_var",
                "Remove an environment variable key from a container's envVars string.",
                JSONObject()
                    .put("id", JSONObject().put("type", "string"))
                    .put("name", JSONObject().put("type", "string"))
                    .put("key", JSONObject().put("type", "string")),
                listOf("key"),
            ),
        )
        .put(
            toolDef(
                "patch_dxwrapper_config",
                "Update key=value entries in dxwrapperConfig (version, videoMemorySize, strict_shader_math, csmt, ...).",
                JSONObject()
                    .put("id", JSONObject().put("type", "string"))
                    .put("name", JSONObject().put("type", "string"))
                    .put("patch", JSONObject().put("type", "object")),
                listOf("patch"),
            ),
        )
        .put(
            toolDef(
                "patch_graphics_driver_config",
                "Update key=value entries in graphicsDriverConfig (version, presentMode, bcnEmulation, syncFrame, ...).",
                JSONObject()
                    .put("id", JSONObject().put("type", "string"))
                    .put("name", JSONObject().put("type", "string"))
                    .put("patch", JSONObject().put("type", "object")),
                listOf("patch"),
            ),
        )
        .put(toolDef("list_metrics", "List powercontrol/metrics-*.jsonl session files."))
        .put(
            toolDef(
                "get_metrics",
                "Analyze latest or named metrics-*.jsonl file on device.",
                JSONObject().put("file", JSONObject().put("type", "string")),
            ),
        )
        .put(toolDef("list_wine_logs", "List files in wine_logs directory."))
        .put(
            toolDef(
                "tail_wine_log",
                "Read tail of latest or named wine log with optional substring filter.",
                JSONObject()
                    .put("name", JSONObject().put("type", "string"))
                    .put("lines", JSONObject().put("type", "integer"))
                    .put("grep", JSONObject().put("type", "string")),
            ),
        )
}
