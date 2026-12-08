package io.cocode.app.accessibility

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CoxMcpRegistrationTest {
    private fun parse(text: String?) = Json.parseToJsonElement(checkNotNull(text)).jsonObject

    @Test fun createsTheServerInMissingOrEmptySettings() {
        for (settings in listOf(null, "", "{}")) {
            val server = parse(CoxMcpRegistration.register(settings))["mcpServers"]!!.jsonObject[BRIDGE_MCP_SERVER_NAME]!!.jsonObject
            assertEquals("true", server["enabled"]!!.jsonPrimitive.content)
            val transport = server["transport"]!!.jsonObject
            assertEquals("stdio", transport["type"]!!.jsonPrimitive.content)
            assertEquals("/usr/bin/node", transport["command"]!!.jsonPrimitive.content)
            assertEquals("/opt/cocode/android-accessibility/mcp.cjs", transport["args"]!!.jsonArray.single().jsonPrimitive.content)
        }
    }

    @Test fun keepsOtherSettingsAndServers() {
        val updated = parse(CoxMcpRegistration.register(
            """{"theme":"dark","mcpServers":{"other":{"enabled":false,"transport":{"type":"http","url":"https://example.com"}}}}""",
        ))
        assertEquals("dark", updated["theme"]!!.jsonPrimitive.content)
        val servers = updated["mcpServers"]!!.jsonObject
        assertEquals(setOf("other", BRIDGE_MCP_SERVER_NAME), servers.keys)
        assertEquals("false", servers["other"]!!.jsonObject["enabled"]!!.jsonPrimitive.content)
    }

    @Test fun leavesAnExistingEntryAndUnreadableSettingsAlone() {
        assertNull(CoxMcpRegistration.register("""{"mcpServers":{"cocode-android":{"enabled":false,"transport":{"type":"stdio","command":"x"}}}}"""))
        assertNull(CoxMcpRegistration.register("{not json"))
        assertNull(CoxMcpRegistration.register("[]"))
        assertNull(CoxMcpRegistration.register("""{"mcpServers":[]}"""))
    }
}
