package io.cocode.app.runtime.storage

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.cocode.app.runtime.RuntimePaths
import io.cocode.app.runtime.SharedStorageStatus
import io.cocode.app.runtime.process.EmbeddedCommandSuite
import io.cocode.app.runtime.process.ProotCommands
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/** Exercises project-only binds with the installed PRoot and real Android shared storage. */
@RunWith(AndroidJUnit4::class)
class SharedStorageGuestBindTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val paths = RuntimePaths.under(context.filesDir)

    private lateinit var sandbox: File
    private lateinit var suite: EmbeddedCommandSuite.Paths
    private val createdSharedDirs = mutableListOf<File>()
    private var available = false

    @Before
    fun setUp() {
        sandbox = File(context.cacheDir, "storage-bind-${System.nanoTime()}").apply { mkdirs() }
        available =
            runCatching {
                paths.prootTmp.mkdirs()
                val root = SharedStorageAccess.defaultHostRoot().apply { mkdirs() }
                val sharedUsable =
                    SharedStorageAccess.granted(context) && root.isDirectory && root.canWrite()
                suite = EmbeddedCommandSuite(File(context.applicationInfo.nativeLibraryDir), paths).resolve()
                sharedUsable && suite.proot.canExecute() && File(paths.rootfs, "bin/sh").isFile
            }.getOrDefault(false)
        assertTrue(
            "needs all-files access, a writable /sdcard/CoCode, the installed PRoot runtime and guest rootfs",
            available,
        )
    }

    @After
    fun tearDown() {
        if (::sandbox.isInitialized) sandbox.deleteRecursively()
        createdSharedDirs.forEach { runCatching { it.deleteRecursively() } }
        createdSharedDirs.clear()
    }

    /** A fresh directory directly under the real public `/sdcard/CoCode`, removed in [tearDown]. */
    private fun newSharedDir(name: String): File {
        val dir = File(SharedStorageAccess.defaultHostRoot(), ".storage-test-${System.nanoTime()}-$name")
        check(dir.mkdirs()) { "cannot create test directory under ${SharedStorageAccess.defaultHostRoot()}" }
        createdSharedDirs += dir
        return dir
    }

    private fun runGuest(
        home: File,
        extraBinds: List<String>,
        script: String,
    ): String {
        home.mkdirs()
        val command = ProotCommands.guestShellCommand(suite.proot, paths.rootfs, home, extraBinds, script)
        val env = ProotCommands.installEnvironment(suite.environment(), paths.prootTmp)
        val process =
            ProcessBuilder(command)
                .directory(sandbox)
                .redirectErrorStream(true)
                .apply {
                    environment().clear()
                    environment().putAll(env)
                }
                .start()
        val output = StringBuilder()
        val reader =
            Thread {
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            synchronized(output) { output.append(line).append('\n') }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
        val finished = process.waitFor(40, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            runCatching { process.inputStream.close() }
        }
        reader.join(5_000)
        val text = synchronized(output) { output.toString() }
        Log.i(TAG, "guest exit=${if (finished) process.exitValue() else "timeout"} output<<<$text>>>")
        assertTrue("guest command timed out: $text", finished)
        assertEquals("guest command failed; output=<<<$text>>>", 0, process.exitValue())
        return text
    }

    @Test
    fun projectsAreSharedAndAgentWritesStayInThePrivateHome() {
        val home = File(sandbox, "home").apply { mkdirs() }
        val workspace = File(sandbox, "workspace").apply { mkdirs() }
        val sharedRoot = newSharedDir("projects-only")
        File(sharedRoot, "projects").mkdirs()
        val configs = mapOf(
            ".codex/config.toml" to "codex/config.toml",
            ".claude/settings.json" to "claude/settings.json",
            ".config/opencode/opencode.json" to "opencode/opencode.json",
        )
        for ((privatePath, publicPath) in configs) {
            File(home, privatePath).apply {
                parentFile?.mkdirs()
                writeText("private")
            }
            File(sharedRoot, publicPath).apply {
                parentFile?.mkdirs()
                writeText("old public")
            }
        }
        val binds = SharedStorageDecision.binds(SharedStorageStatus.Active, home, workspace, sharedRoot)
        SharedStorageLayout.mountPointsFor(home, binds).forEach { it.mkdirs() }
        val configWrites = configs.keys.joinToString("\n") { path ->
            "test \"$(cat '$path')\" = private\nprintf updated > '$path'"
        }
        runGuest(
            home,
            extraBinds = binds.specs().drop(1),
            script = """
                set -eu
                printf public > projects/shared-test
                printf private > projects-private/private-test
                $configWrites
            """.trimIndent(),
        )
        assertEquals("public", File(sharedRoot, "projects/shared-test").readText())
        assertEquals("private", File(workspace, "private-test").readText())
        for ((privatePath, publicPath) in configs) {
            assertEquals("updated", File(home, privatePath).readText())
            assertEquals("old public", File(sharedRoot, publicPath).readText())
        }
    }

    private companion object {
        const val TAG = "SharedStorageGuestBind"
    }
}
