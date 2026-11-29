package io.cocode.app.runtime.manifest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RuntimeManifestTest {
    private val architecture = RuntimeArchitecture("https://example.com/alpine.tar.gz", "a".repeat(64))
    private val t3 = T3Spec(version = "0.1.1")

    private fun manifest(arch: RuntimeArchitecture = architecture) = RuntimeManifest(
        schemaVersion = 1,
        runtimeVersion = "2026.10.31.1",
        alpineVersion = "3.24.1",
        port = 3773,
        t3 = t3,
        architectures = mapOf("arm64-v8a" to arch, "x86_64" to arch),
    )

    @Test
    fun `valid manifest resolves architecture and Cox npm package`() {
        manifest().validate()
        assertEquals(architecture, manifest().architecture("arm64-v8a"))
        assertEquals("@doublepi123/cox", manifest().t3.npmPackage)
    }

    @Test
    fun `manifest rejects insecure roots malformed pins and unsupported schema`() {
        assertThrows(IllegalArgumentException::class.java) {
            architecture.copy(alpineUrl = "http://example.com/archive.tar.gz").validate("arm64-v8a")
        }
        assertThrows(IllegalArgumentException::class.java) {
            architecture.copy(alpineSha256 = "not-a-hash").validate("arm64-v8a")
        }
        assertThrows(IllegalArgumentException::class.java) { manifest().copy(schemaVersion = 2).validate() }
    }

    @Test
    fun `Cox version and npm package are strict`() {
        assertThrows(IllegalArgumentException::class.java) {
            manifest().copy(t3 = t3.copy(version = "0.1")).validate()
        }
        assertThrows(IllegalArgumentException::class.java) {
            manifest().copy(t3 = t3.copy(npmPackage = "cox; echo unsafe")).validate()
        }
    }

    @Test
    fun `reader ignores legacy agent fields in an old manifest`() {
        val json = """{"schemaVersion":1,"runtimeVersion":"r","alpineVersion":"3.24.1","port":3773,"t3":{"npmPackage":"@doublepi123/cox","version":"0.1.1"},"agents":[{"id":"codex"}],"architectures":{"x86_64":{"alpineUrl":"https://example.com/x.tar.gz","alpineSha256":"${"b".repeat(64)}"}}}"""
        val parsed = RuntimeManifestReader { json }.read()
        assertEquals("0.1.1", parsed.t3.version)
        assertEquals(3773, parsed.port)
    }
}
