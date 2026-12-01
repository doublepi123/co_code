package io.cocode.app.runtime.storage

import io.cocode.app.runtime.RuntimePaths
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.Paths

/** Retires the old Agent mappings using data already in app-private storage. */
internal object LegacyAgentStorage {
    private val codexEntries = listOf("config.toml", "AGENTS.md", "AGENTS.override.md", "skills", "rules", "prompts")

    fun restoreCodex(home: File) {
        val codex = File(home, ".codex")
        if (!codex.isRealDirectory()) return
        val stash = File(codex, ".cocode-private")
        val hasStash = stash.isRealDirectory()
        for (name in codexEntries) {
            val entry = File(codex, name).toPath()
            val stashed = File(stash, name).toPath()
            val isOldLink = Files.isSymbolicLink(entry) &&
                Paths.get("/root/.codex").resolve(Files.readSymbolicLink(entry)).normalize() ==
                Paths.get("/root/.codex-shared", name)
            if (isOldLink) Files.delete(entry)
            // A stashed directory cannot atomically replace a symlink. If interrupted after the
            // unlink, the next start can restore the stash into the still-missing destination.
            if (hasStash && Files.exists(stashed, NOFOLLOW_LINKS) && !Files.exists(entry, NOFOLLOW_LINKS)) {
                Files.move(stashed, entry, ATOMIC_MOVE)
            }
        }
    }

    fun restoreOpenCode(paths: RuntimePaths) {
        val privateRoot = File(paths.root, "home-private")
        val legacy = File(privateRoot, "opencode")
        if (!privateRoot.isRealDirectory() || !legacy.isRealDirectory()) return
        val config = File(paths.home, ".config")
        val openCode = File(config, "opencode")
        if (!config.ensureRealDirectory() || !openCode.ensureRealDirectory()) return

        val service = File(legacy, "service.json")
        val existingService = File(openCode, "service.json")
        if (service.isNonEmptyFile()) {
            // The old launcher adopted a non-empty, newer copy from the private home.
            val privateIsNewer = existingService.isNonEmptyFile() && existingService.lastModified() > service.lastModified()
            if (Files.isRegularFile(existingService.toPath(), NOFOLLOW_LINKS) || !existingService.existsNoFollow()) {
                retireBindSource(service, existingService, preferExisting = privateIsNewer)
            }
        }
        val modules = File(legacy, "node_modules")
        val existingModules = File(openCode, "node_modules")
        // The old launcher preferred the canonical modules when populated. Rename the tree to
        // preserve its links verbatim at the same path OpenCode saw inside the guest.
        if (modules.isRealDirectory() && modules.list()?.isNotEmpty() == true &&
            (existingModules.isRealDirectory() || !existingModules.existsNoFollow())
        ) {
            retireBindSource(modules, existingModules, preferExisting = false)
        }
    }

    private fun retireBindSource(source: File, destination: File, preferExisting: Boolean) {
        val backup = File(source.parentFile, ".project-only-backup")
        if (preferExisting || destination.existsNoFollow()) {
            if (!backup.ensureRealDirectory()) return
            val previous = if (preferExisting) source else destination
            val saved = File(backup, previous.name)
            if (saved.existsNoFollow()) return
            Files.move(previous.toPath(), saved.toPath(), ATOMIC_MOVE)
        }
        // If interrupted after backing up the old destination, the source is still in place and
        // the next start can finish moving it into the now-empty destination.
        if (!preferExisting) Files.move(source.toPath(), destination.toPath(), ATOMIC_MOVE)
    }

    private fun File.isRealDirectory() = Files.isDirectory(toPath(), NOFOLLOW_LINKS)
    private fun File.existsNoFollow() = Files.exists(toPath(), NOFOLLOW_LINKS)
    private fun File.isNonEmptyFile() = Files.isRegularFile(toPath(), NOFOLLOW_LINKS) && length() > 0L
    private fun File.ensureRealDirectory(): Boolean {
        if (!existsNoFollow()) mkdir()
        return isRealDirectory()
    }
}
