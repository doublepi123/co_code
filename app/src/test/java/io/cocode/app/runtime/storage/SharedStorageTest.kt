package io.cocode.app.runtime.storage

import io.cocode.app.runtime.RuntimePaths
import io.cocode.app.runtime.SharedStorageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Paths

class SharedStorageTest {
    @get:Rule val folder = TemporaryFolder()

    private val paths by lazy { RuntimePaths(folder.newFolder("runtime")) }
    private val publicRoot by lazy { File(folder.root, "CoCode") }
    private var enabled = false
    private var granted = true
    private val controller by lazy {
        SharedStorageControllerImpl(
            paths,
            publicRoot,
            object : SharedStoragePrefs {
                override fun enabled() = enabled
                override fun setEnabled(enabled: Boolean) {
                    this@SharedStorageTest.enabled = enabled
                }
            },
            SharedStoragePermission { granted },
        )
    }

    @Test
    fun `sharing binds only projects and keeps the private workspace accessible`() {
        controller.setEnabled(true)
        val binds = controller.prepareForStart()
        assertEquals(SharedStorageStatus.Active, controller.state.value.status)
        assertEquals(
            listOf(
                "${paths.home.absolutePath}:/root",
                "${publicRoot.absolutePath}/projects:/root/projects",
                "${paths.workspace.absolutePath}:/root/projects-private",
            ),
            binds.specs(),
        )
        assertEquals(setOf("projects", "README.txt"), publicRoot.list()!!.toSet())
        assertTrue(File(paths.home, "projects").isDirectory)
        assertTrue(File(paths.home, "projects-private").isDirectory)
        assertFalse(File(paths.home, ".codex-shared").exists())
        assertFalse(File(paths.home, ".claude").exists())
        assertFalse(File(paths.home, ".config/opencode").exists())
    }

    @Test
    fun `permission and toggle changes require a restart only when project binds differ`() {
        val state = controller.state
        val privateBinds = controller.prepareForStart()
        assertEquals(SharedStorageStatus.Off, state.value.status)
        assertEquals(listOf("${paths.home.absolutePath}:/root", "${paths.workspace.absolutePath}:/root/projects"), privateBinds.specs())
        assertFalse(publicRoot.exists())
        controller.recordStarted(privateBinds)

        granted = false
        controller.setEnabled(true)
        assertEquals(SharedStorageStatus.NeedsPermission, state.value.status)
        assertEquals(privateBinds, controller.prepareForStart())
        assertFalse(state.value.restartRequired)

        granted = true
        controller.refreshPermission()
        assertTrue(state.value.restartRequired)
        controller.recordStarted(controller.prepareForStart())
        assertFalse(state.value.restartRequired)

        controller.setEnabled(false)
        assertTrue(state.value.restartRequired)
        assertEquals(privateBinds, controller.prepareForStart())
        controller.recordStopped()
        assertFalse(state.value.restartRequired)
    }

    @Test
    fun `unusable projects path falls back to the private workspace`() {
        write(publicRoot, "projects", "existing file")
        controller.setEnabled(true)
        assertEquals(SharedStorageStatus.NeedsPermission, controller.state.value.status)
        assertEquals(paths.workspace, controller.prepareForStart().projectsHostPath)
        assertEquals("existing file", File(publicRoot, "projects").readText())
    }

    @Test
    fun `upgrading restores Codex stash and leaves all old public agent files in place`() {
        val publicConfig = write(publicRoot, "codex/config.toml", "old public config")
        val publicClaude = write(publicRoot, "claude/settings.json", "old public settings")
        val publicOpenCode = write(publicRoot, "opencode/opencode.json", "old public settings")
        val oldReadme = write(publicRoot, "README.txt", "old mappings")
        val codex = File(paths.home, ".codex")
        write(codex, ".cocode-private/config.toml", "private config")
        write(codex, ".cocode-private/skills/example/SKILL.md", "private skill")
        write(codex, ".cocode-private/AGENTS.md", "private rules after interrupted restore")
        write(codex, "auth.json", "private sign-in")
        write(codex, "AGENTS.override.md", "current override")
        Files.createSymbolicLink(File(codex, "config.toml").toPath(), Paths.get("/root/.codex-shared/config.toml"))
        Files.createSymbolicLink(File(codex, "skills").toPath(), Paths.get("../.codex-shared/skills"))
        Files.createSymbolicLink(File(codex, "rules").toPath(), Paths.get("/root/.codex-shared/rules"))
        Files.createSymbolicLink(File(codex, "prompts").toPath(), Paths.get("../custom-prompts"))

        controller.setEnabled(true)
        val binds = controller.prepareForStart()
        assertEquals(binds, controller.prepareForStart())

        assertEquals("private config", File(codex, "config.toml").readText())
        assertEquals("private skill", File(codex, "skills/example/SKILL.md").readText())
        assertEquals("private rules after interrupted restore", File(codex, "AGENTS.md").readText())
        assertEquals("private sign-in", File(codex, "auth.json").readText())
        assertEquals("current override", File(codex, "AGENTS.override.md").readText())
        assertFalse(Files.exists(File(codex, "rules").toPath(), NOFOLLOW_LINKS))
        assertEquals(Paths.get("../custom-prompts"), Files.readSymbolicLink(File(codex, "prompts").toPath()))
        assertEquals("old public config", publicConfig.readText())
        assertEquals("old public settings", publicClaude.readText())
        assertEquals("old public settings", publicOpenCode.readText())
        assertEquals(SharedStorageLayout.readme(), oldReadme.readText())
    }

    @Test
    fun `upgrading moves previously bound private OpenCode files without losing conflicts or changing links`() {
        val legacy = File(paths.root, "home-private/opencode")
        val openCode = File(paths.home, ".config/opencode")
        val previous = write(openCode, "service.json", "older private config")
        val canonical = write(legacy, "service.json", "previously bound private config")
        assertTrue(previous.setLastModified(canonical.lastModified() - 10_000))
        write(openCode, "node_modules/old-package/file", "private package")
        write(legacy, "node_modules/current-package/file", "previously bound package")
        val target = Paths.get("/root/.config/opencode/node_modules/current-package")
        Files.createSymbolicLink(File(legacy, "node_modules/link").toPath(), target)

        controller.prepareForStart()
        controller.prepareForStart()

        assertEquals("previously bound private config", previous.readText())
        assertEquals("previously bound package", File(openCode, "node_modules/current-package/file").readText())
        assertEquals(target, Files.readSymbolicLink(File(openCode, "node_modules/link").toPath()))
        assertEquals("older private config", File(legacy, ".project-only-backup/service.json").readText())
        assertEquals("private package", File(legacy, ".project-only-backup/node_modules/old-package/file").readText())
        assertFalse(publicRoot.exists())
    }

    private fun write(root: File, name: String, text: String) = File(root, name).apply {
        parentFile?.mkdirs()
        writeText(text)
    }
}
