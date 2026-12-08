package io.cocode.app.accessibility

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

internal const val BRIDGE_MCP_SERVER_NAME = "cocode-android"

/**
 * Adds the bridge's stdio server to Cox's environment-wide `mcpServers` so every local agent session
 * gets it. An existing entry is the user's (possibly disabled) choice and is never rewritten.
 */
internal object CoxMcpRegistration {
    private val json = Json { prettyPrint = true }

    private val server = buildJsonObject {
        put("enabled", true)
        put("transport", buildJsonObject {
            put("type", "stdio")
            put("command", "/usr/bin/node")
            put("args", JsonArray(listOf(JsonPrimitive("$BRIDGE_GUEST_DIR/mcp.cjs"))))
            put("env", JsonArray(emptyList()))
        })
    }

    /** Returns the new settings text, or null when nothing should be written. */
    fun register(settings: String?): String? {
        val root = if (settings.isNullOrBlank()) JsonObject(emptyMap())
            else runCatching { json.parseToJsonElement(settings) }.getOrNull() as? JsonObject ?: return null
        val servers = when (val current = root["mcpServers"]) {
            null -> JsonObject(emptyMap())
            is JsonObject -> current
            else -> return null
        }
        if (BRIDGE_MCP_SERVER_NAME in servers) return null
        val updated = JsonObject(root + ("mcpServers" to JsonObject(servers + (BRIDGE_MCP_SERVER_NAME to server))))
        return json.encodeToString(JsonObject.serializer(), updated) + "\n"
    }

    /** Cox reads settings at startup, so this runs before the server is launched. */
    fun registerIn(file: File) {
        val updated = register(file.takeIf { it.isFile }?.readText()) ?: return
        file.parentFile?.mkdirs()
        val staged = File(file.parentFile, "${file.name}.cocode-tmp")
        staged.writeText(updated)
        check(staged.renameTo(file)) { "Could not replace ${file.name}" }
    }
}
