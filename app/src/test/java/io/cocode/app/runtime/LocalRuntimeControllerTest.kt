package io.cocode.app.runtime

import io.cocode.app.runtime.install.InstallReporter
import io.cocode.app.runtime.install.InstalledRuntime
import io.cocode.app.runtime.install.PackageVersionSource
import io.cocode.app.runtime.install.PackageVersions
import io.cocode.app.runtime.install.RuntimeInstaller
import io.cocode.app.runtime.install.RuntimeMetadata
import io.cocode.app.runtime.process.HealthProbe
import io.cocode.app.runtime.process.HealthReport
import io.cocode.app.runtime.process.RuntimeServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private val pins = PackageVersions(t3 = "0.1.6-pw.5")

private fun runtimeWith(
    root: File,
    versions: PackageVersions = pins,
): InstalledRuntime {
    val rootfs = File(root, "rootfs")
    File(rootfs, "opt/t3/bin.mjs").apply {
        parentFile?.mkdirs()
        writeText("")
    }
    File(rootfs, "opt/t3/client/index.html").apply {
        parentFile?.mkdirs()
        writeText("")
    }
    val servers =
        versions.servers.takeIf { it.isNotEmpty() }
            ?: mapOf(ServerKind.T3 to versions.t3)
    return InstalledRuntime(
        metadata =
            RuntimeMetadata(
                runtimeVersion = "r",
                alpineVersion = "3.24.1",
                abi = "arm64-v8a",
                port = 3773,
                t3Version = servers[ServerKind.T3] ?: versions.t3,
                servers = servers.mapKeys { (kind, _) -> kind.id },
                installedAt = 1L,
            ),
        rootfs = rootfs,
    )
}

/**
 * Controller state machine tests. The watchdog is driven with bounded virtual-time steps, and the
 * controller scopes are cancelled inside each test body (see [controllerTest]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalRuntimeControllerTest {
    @get:Rule val folder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun cancelScopes() {
        scopes.forEach { it.cancel() }
        scopes.clear()
    }

    private fun controllerTest(body: suspend TestScope.() -> Unit): TestResult =
        runTest {
            try {
                body()
            } finally {
                scopes.forEach { it.cancel() }
            }
        }

    private class FakeInstaller(
        private val root: File,
        var installed: InstalledRuntime? = null,
        var installFails: Boolean = false,
    ) : RuntimeInstaller {
        var failWith: Throwable? = null
        var updateFailWith: Throwable? = null
        var applyFailWith: Throwable? = null
        /** Hook run inside update, used to interleave a Stop with the maintenance operation. */
        var onUpdate: (() -> Unit)? = null
        val installServerCalls = mutableListOf<Set<ServerKind>>()
        val updateCalls = mutableListOf<PackageVersions>()
        val applyServerCalls = mutableListOf<Set<ServerKind>>()
        var discarded = 0
        var removed = 0
        var recovered = 0

        override fun recover(): Boolean {
            recovered++
            return false
        }

        override fun installedRuntime(): InstalledRuntime? = installed

        override suspend fun install(
            report: InstallReporter,
            servers: Set<ServerKind>,
        ): InstalledRuntime {
            installServerCalls += servers
            report.step(InstallStep.DownloadRootfs, 0.5f, "half")
            failWith?.let { throw it }
            if (installFails) error("network down")
            val versions =
                PackageVersions(
                    t3 = "0.1.6-pw.5",
                    servers = servers.associateWith { kind -> if (kind == ServerKind.T3) "0.1.6-pw.5" else "2.5.3" },
                )
            return runtimeWith(root, versions).also { installed = it }
        }

        override suspend fun update(
            report: InstallReporter,
            versions: PackageVersions,
        ): InstalledRuntime {
            updateCalls += versions
            report.step(InstallStep.CopyEnvironment, null, null, MessageKey.ProgressCopyingEnvironment)
            updateFailWith?.let { throw it }
            onUpdate?.invoke()
            val current = checkNotNull(installed)
            val currentServers =
                current.metadata.servers.mapNotNull { (id, version) -> ServerKind.fromId(id)?.let { it to version } }.toMap()
            val nextServers =
                buildMap {
                    putAll(currentServers)
                    if (ServerKind.T3 in currentServers) put(ServerKind.T3, versions.t3)
                    putAll(versions.servers)
                }
            val next = versions.copy(servers = nextServers)
            return runtimeWith(root, next).also { installed = it }
        }

        override suspend fun applyServers(
            report: InstallReporter,
            selected: Set<ServerKind>,
        ): InstalledRuntime {
            applyServerCalls += selected
            applyFailWith?.let { throw it }
            val current = checkNotNull(installed)
            val next =
                current.copy(
                    metadata =
                        current.metadata.copy(
                            servers =
                                selected
                                    .associateWith { kind ->
                                        current.metadata.servers[kind.id]
                                            ?: if (kind == ServerKind.T3) "0.1.6-pw.5" else "2.5.3"
                                    }.mapKeys { (kind, _) -> kind.id },
                        ),
                )
            installed = next
            return next
        }

        override fun discardEnvironment() {
            discarded++
            installed = null
        }

        override fun removeAll() {
            removed++
            installed = null
        }
    }

    private class FakeServer(
        var startError: Throwable? = null,
    ) : RuntimeServer {
        val passwords = mutableListOf<String>()
        var startAttempts = 0
        var failNextStarts = 0
        var alive = false
        var stops = 0
        /** Runs inside stop(), so a later Stop can be interleaved with a maintenance stop stage. */
        var onStop: (() -> Unit)? = null
        private var launch = 0L

        override fun start(
            runtime: InstalledRuntime,
            uiPassword: String,
            onLog: (String) -> Unit,
            isCancelled: () -> Boolean,
        ): Long {
            startAttempts++
            startError?.let { throw it }
            if (failNextStarts > 0) {
                failNextStarts--
                error("restart did not come up")
            }
            passwords += uiPassword
            alive = true
            return ++launch
        }

        override fun stop() {
            stops++
            alive = false
            onStop?.invoke()
        }

        override fun isAlive(): Boolean = alive

        override fun readyLaunchId(): Long? = if (alive) launch else null
    }

    private class FakeHealth(
        var ok: Boolean = true,
    ) : HealthProbe {
        override fun read(port: Int): HealthReport? = if (ok) HealthReport(environmentId = "a") else null
    }

    private fun TestScope.controller(
        installer: FakeInstaller,
        server: RuntimeServer,
        health: HealthProbe = FakeHealth(),
        abi: String = "arm64-v8a",
        states: MutableList<RuntimeState>? = null,
        killed: MutableList<Int>? = null,
        requested: MutableList<RuntimeOperation>? = null,
        serverSelection: ServerSelectionStore = InMemoryServerSelectionStore(),
        policy: RestartPolicy = RestartPolicy(listOf(1_000L, 2_000L), healthyResetMillis = 120_000L),
        watchdogPollMillis: Long = 500L,
        versionSource: PackageVersionSource? = null,
        serverFor: ((ServerKind) -> RuntimeServer)? = null,
        pinnedT3Version: String = "0.1.6-pw.5",
    ): DefaultLocalRuntimeController {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + StandardTestDispatcher(testScheduler))
        scopes += scope
        return DefaultLocalRuntimeController(
            paths = RuntimePaths(folder.root),
            abi = abi,
            installer = installer,
            serverFor = serverFor ?: { server },
            healthFor = { health },
            uiPassword = { _, _ -> "ui-secret" },
            serverSelectionStore = serverSelection,
            pinnedT3Version = pinnedT3Version,
            listener = RuntimeStateListener { state -> states?.add(state) },
            foregroundStarter = ForegroundStarter { op -> requested?.add(op) },
            killOwned = { killed?.add(1) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scope = scope,
            nowMillis = { testScheduler.currentTime },
            restartPolicy = policy,
            watchdogPollMillis = watchdogPollMillis,
            supportedAbis = setOf("arm64-v8a", "x86_64"),
            versionSource = versionSource,
        )
    }

    private fun TestScope.step(millis: Long = 0L) {
        runCurrent()
        if (millis > 0) advanceTimeBy(millis)
        runCurrent()
    }

    @Test
    fun `fresh device reports NotInstalled after recovery with nothing installed`() =
        controllerTest {
            val controller = controller(FakeInstaller(folder.root), FakeServer())
            controller.initialize()
            step()

            assertEquals(RuntimeState.NotInstalled, controller.state.value)
            assertEquals(setOf(ServerKind.T3), controller.servers.value.selected)
            assertTrue(controller.servers.value.installed.isEmpty())
            assertEquals(null, controller.info.value)
        }

    @Test
    fun `unsupported abi short-circuits`() =
        controllerTest {
            val controller = controller(FakeInstaller(folder.root), FakeServer(), abi = "armeabi-v7a")
            controller.initialize()
            step()
            assertEquals(RuntimeState.UnsupportedAbi, controller.state.value)
        }

    @Test
    fun `install passes the selected servers and reaches Running with the t3 version`() =
        controllerTest {
            val installer = FakeInstaller(folder.root)
            val server = FakeServer()
            val controller = controller(installer, server)
            controller.initialize()
            step()

            controller.perform(RuntimeOperation.Install)
            step()

            assertEquals(listOf(setOf(ServerKind.T3)), installer.installServerCalls)
            assertTrue(controller.state.value is RuntimeState.Running)
            assertEquals("ui-secret", server.passwords.single())
            assertEquals("0.1.6-pw.5", controller.info.value?.t3Version)
            assertEquals(mapOf(ServerKind.T3 to "0.1.6-pw.5"), controller.info.value?.serverVersions)
            assertEquals(mapOf(ServerKind.T3 to "0.1.6-pw.5"), controller.servers.value.installed)
            controller.perform(RuntimeOperation.Stop)
            step()
        }

    @Test
    fun `a second Start while Running does not restart the server`() =
        controllerTest {
            val server = FakeServer()
            val controller = controller(FakeInstaller(folder.root, installed = runtimeWith(folder.root)), server)
            controller.initialize()
            step()
            controller.perform(RuntimeOperation.Start)
            step()
            controller.perform(RuntimeOperation.Start)
            step()

            assertEquals(1, server.startAttempts)
            assertTrue(controller.state.value is RuntimeState.Running)
            controller.perform(RuntimeOperation.Stop)
            step()
        }

    @Test
    fun `stop kills owned processes and ends Stopped`() =
        controllerTest {
            val killed = mutableListOf<Int>()
            val controller = controller(FakeInstaller(folder.root, installed = runtimeWith(folder.root)), FakeServer(), killed = killed)
            controller.initialize()
            step()
            controller.perform(RuntimeOperation.Start)
            step()
            controller.perform(RuntimeOperation.Stop)
            step()

            assertEquals(RuntimeState.Stopped, controller.state.value)
            assertTrue(killed.isNotEmpty())
        }

    @Test
    fun `repair installs the selected servers and never discards the live environment first`() =
        controllerTest {
            val installer = FakeInstaller(folder.root, installed = runtimeWith(folder.root))
            val controller = controller(installer, FakeServer())
            controller.initialize()
            step()

            controller.perform(RuntimeOperation.Repair)
            step()

            assertEquals(listOf(setOf(ServerKind.T3)), installer.installServerCalls)
            assertEquals(0, installer.discarded)
        }

    @Test
    fun `install failure is tagged Install so Retry reinstalls`() =
        controllerTest {
            val installer = FakeInstaller(folder.root)
            installer.failWith = UserFacingException(MessageKey.ServerInstallFailed, "bad bundle", detail = "sha")
            val controller = controller(installer, FakeServer())
            controller.perform(RuntimeOperation.Install)
            step()

            val failed = controller.state.value as RuntimeState.Failed
            assertEquals(FailurePhase.Install, failed.phase)
            assertEquals(MessageKey.ServerInstallFailed, failed.messageKey)
            assertEquals("sha", failed.detail)
        }

    @Test
    fun `crash recovery exhausts the budget and ends Failed(Runtime)`() =
        controllerTest {
            val server = FakeServer()
            val health = FakeHealth(ok = true)
            val controller =
                controller(
                    FakeInstaller(folder.root, installed = runtimeWith(folder.root)),
                    server,
                    health = health,
                    policy = RestartPolicy(listOf(1_000L), healthyResetMillis = 120_000L),
                )
            controller.initialize()
            step()
            controller.perform(RuntimeOperation.Start)
            step()
            health.ok = false

            repeat(30) { step(500L) }

            assertTrue(controller.state.value is RuntimeState.Failed)
            assertEquals(FailurePhase.Runtime, (controller.state.value as RuntimeState.Failed).phase)
            assertFalse(controller.busy.value)
        }

    @Test
    fun `uninstall returns to NotInstalled and clears the update state`() =
        controllerTest {
            val installer =
                FakeInstaller(
                    folder.root,
                    installed = runtimeWith(folder.root, PackageVersions("0.1.4-pw.1")),
                )
            val controller = controller(installer, FakeServer())
            controller.initialize()
            step()
            assertTrue(controller.updates.value.available != null)

            controller.perform(RuntimeOperation.Uninstall)
            step()

            assertEquals(RuntimeState.NotInstalled, controller.state.value)
            assertEquals(1, installer.removed)
            assertEquals(RuntimeUpdateState(), controller.updates.value)
            assertTrue(controller.servers.value.installed.isEmpty())
        }

    // --- Updates ---

    private class FixedSource(
        var answer: PackageVersions? = null,
        var error: Throwable? = null,
    ) : PackageVersionSource {
        var calls = 0

        override suspend fun latest(pinned: PackageVersions): PackageVersions {
            calls++
            error?.let { throw it }
            return answer ?: pinned
        }
    }

    @Test
    fun `bundled pins newer than the installed runtime are offered without network`() =
        controllerTest {
            val installed =
                FakeInstaller(
                    folder.root,
                    installed = runtimeWith(folder.root, PackageVersions("0.1.4-pw.1")),
                )
            val controller = controller(installed, FakeServer())
            controller.initialize()
            step()

            val available = controller.updates.value.available
            assertEquals(VersionChange("0.1.4-pw.1", "0.1.6-pw.5"), available?.t3)
            // Only Cox is tracked: a T3-only install carries no server changes.
            assertTrue(available!!.servers.isEmpty())
            assertTrue(available.hasChanges)
            assertFalse(controller.updates.value.checkFailed)
        }

    @Test
    fun `a registry answer newer than the installed versions is offered`() =
        controllerTest {
            val controller =
                controller(
                    FakeInstaller(folder.root, installed = runtimeWith(folder.root)),
                    FakeServer(),
                    versionSource = FixedSource(PackageVersions("0.1.7-pw.1")),
                )
            controller.initialize()
            step()
            controller.checkForUpdates()
            step()

            val update = controller.updates.value.available
            assertEquals(VersionChange("0.1.6-pw.5", "0.1.7-pw.1"), update?.t3)
            assertTrue(update!!.servers.isEmpty())
        }

    @Test
    fun `a failed check sets checkFailed and keeps the bundled target`() =
        controllerTest {
            val controller =
                controller(
                    FakeInstaller(folder.root, installed = runtimeWith(folder.root, PackageVersions("0.1.4-pw.1"))),
                    FakeServer(),
                    versionSource = FixedSource(error = java.io.IOException("offline")),
                )
            controller.initialize()
            step()

            assertTrue(controller.updates.value.checkFailed)
            assertEquals("0.1.6-pw.5", controller.updates.value.available?.t3?.target)
        }

    @Test
    fun `a legacy t3 bundle is always offered the cox release even though it sorts higher`() =
        controllerTest {
            val controller =
                controller(
                    FakeInstaller(
                        folder.root,
                        installed = runtimeWith(folder.root, PackageVersions("0.1.6-pw.6")),
                    ),
                    FakeServer(),
                    versionSource = FixedSource(PackageVersions("0.1.1")),
                    pinnedT3Version = "0.1.1",
                )
            controller.initialize()
            step()
            controller.checkForUpdates()
            step()

            val update = controller.updates.value.available
            assertEquals(VersionChange("0.1.6-pw.6", "0.1.1"), update?.t3)
            assertTrue(update!!.replacesLegacyT3)
            assertEquals("0.1.1", controller.updates.value.available?.t3?.target)
        }

    @Test
    fun `a failed check still offers replacing a legacy bundle with the pinned cox version`() =
        controllerTest {
            val controller =
                controller(
                    FakeInstaller(
                        folder.root,
                        installed = runtimeWith(folder.root, PackageVersions("0.1.6-pw.6")),
                    ),
                    FakeServer(),
                    versionSource = FixedSource(error = java.io.IOException("offline")),
                    pinnedT3Version = "0.1.1",
                )
            controller.initialize()
            step()

            assertEquals(VersionChange("0.1.6-pw.6", "0.1.1"), controller.updates.value.available?.t3)
            assertTrue(controller.updates.value.available!!.replacesLegacyT3)
        }

    @Test
    fun `a cox bundle newer than the pinned version is never offered a downgrade`() =
        controllerTest {
            val controller =
                controller(
                    FakeInstaller(folder.root, installed = runtimeWith(folder.root, PackageVersions("0.2.0"))),
                    FakeServer(),
                    pinnedT3Version = "0.1.1",
                )
            controller.initialize()
            step()
            assertEquals(null, controller.updates.value.available)
        }

    @Test
    fun `a same version Cox bundle is offered npm migration`() = controllerTest {
        val controller = controller(
            FakeInstaller(folder.root, installed = runtimeWith(folder.root, PackageVersions("0.1.14"))),
            FakeServer(),
            pinnedT3Version = "0.1.14",
        )
        controller.initialize()
        step()
        val offer = controller.updates.value.available!!
        assertEquals(VersionChange("0.1.14", "0.1.14"), offer.t3)
        assertTrue(offer.migratesCoxToNpm)
        assertFalse(offer.replacesLegacyT3)
        assertTrue(offer.hasChanges)
    }

    @Test
    fun `a migrated npm Cox does not offer migration again`() = controllerTest {
        val runtime = runtimeWith(folder.root, PackageVersions("0.1.14"))
        val rootfs = runtime.rootfs
        val module = File(rootfs, "usr/local/lib/node_modules/@doublepi123/cox")
        File(module, "dist/client").mkdirs()
        File(module, "node_modules/node-pty").mkdirs()
        File(module, "dist/bin.mjs").writeText("")
        File(module, "dist/client/index.html").writeText("")
        File(module, "package.json").writeText("""{"name":"@doublepi123/cox","version":"0.1.14"}""")
        val controller = controller(FakeInstaller(folder.root, installed = runtime), FakeServer(), pinnedT3Version = "0.1.14")
        controller.initialize()
        step()
        assertEquals(null, controller.updates.value.available)
    }

    @Test
    fun `update restarts the server and passes the Cox target`() =
        controllerTest {
            val installed =
                FakeInstaller(
                    folder.root,
                    installed = runtimeWith(folder.root, PackageVersions("0.1.4-pw.1")),
                )
            val controller = controller(installed, FakeServer())
            controller.initialize()
            step()
            controller.perform(RuntimeOperation.Start)
            step()
            assertTrue(controller.state.value is RuntimeState.Running)

            controller.perform(RuntimeOperation.Update)
            step()

            assertEquals(PackageVersions("0.1.6-pw.5"), installed.updateCalls.single())
            assertTrue(controller.state.value is RuntimeState.Running)
            assertEquals(null, controller.updates.value.lastFailure)
            assertEquals("0.1.6-pw.5", controller.info.value?.t3Version)
            assertEquals(mapOf(ServerKind.T3 to "0.1.6-pw.5"), controller.servers.value.installed)
            controller.perform(RuntimeOperation.Stop)
            step()
        }

    @Test
    fun `a failed update keeps the runtime usable and records the reason`() =
        controllerTest {
            val installed =
                FakeInstaller(
                    folder.root,
                    installed = runtimeWith(folder.root, PackageVersions("0.1.4-pw.1")),
                )
            installed.updateFailWith = UserFacingException(MessageKey.UpdateNotEnoughSpace, "no space", detail = "df")
            val controller = controller(installed, FakeServer())
            controller.initialize()
            step()
            controller.perform(RuntimeOperation.Start)
            step()

            controller.perform(RuntimeOperation.Update)
            step()

            assertTrue(controller.state.value is RuntimeState.Running)
            assertEquals(MessageKey.UpdateNotEnoughSpace, controller.updates.value.lastFailure?.messageKey)
            assertEquals("df", controller.updates.value.lastFailure?.detail)
            assertEquals("0.1.4-pw.1", controller.info.value?.t3Version)
            assertTrue(controller.updates.value.available != null)
            controller.perform(RuntimeOperation.Stop)
            step()
        }

    @Test
    fun `automatic checks are throttled and manual checks ignore the throttle`() =
        controllerTest {
            val source = FixedSource(answer = pins)
            val controller =
                controller(
                    FakeInstaller(folder.root, installed = runtimeWith(folder.root)),
                    FakeServer(),
                    versionSource = source,
                )
            controller.initialize()
            step()
            assertEquals(1, source.calls)

            controller.checkForUpdates()
            step()
            assertEquals(2, source.calls)
        }

    @Test
    fun `a Stop queued after Repair suppresses the repair auto-start`() =
        controllerTest {
            val installer = FakeInstaller(folder.root, installed = runtimeWith(folder.root))
            val requested = mutableListOf<RuntimeOperation>()
            val controller = controller(installer, FakeServer(), requested = requested)
            controller.initialize()
            step()

            controller.repair()
            controller.stop()
            assertEquals(listOf(RuntimeOperation.Repair, RuntimeOperation.Stop), requested)

            controller.perform(RuntimeOperation.Repair)
            step()

            assertEquals("the user-requested repair still installs", 1, installer.installServerCalls.size)
            assertFalse(controller.state.value is RuntimeState.Running)
            assertFalse(controller.state.value is RuntimeState.Starting)
            assertEquals(RuntimeState.Stopped, controller.state.value)
        }

    @Test
    fun `a Stop during Restart's stop stage suppresses the new start`() =
        controllerTest {
            val installer = FakeInstaller(folder.root, installed = runtimeWith(folder.root))
            val server = FakeServer()
            val controller = controller(installer, server)
            controller.initialize()
            step()
            controller.perform(RuntimeOperation.Start)
            step()
            assertTrue(controller.state.value is RuntimeState.Running)
            assertEquals(1, server.startAttempts)

            server.onStop = { controller.stop() }
            controller.restart()
            controller.perform(RuntimeOperation.Restart)
            step()

            assertEquals("the stopped server must not be started again", 1, server.startAttempts)
            assertFalse(controller.state.value is RuntimeState.Running)
            assertEquals(RuntimeState.Stopped, controller.state.value)
        }

    @Test
    fun `a Stop during an update suppresses the automatic restart`() =
        controllerTest {
            val installer = FakeInstaller(folder.root, installed = runtimeWith(folder.root, PackageVersions("0.1.4-pw.1")))
            val controller = controller(installer, FakeServer())
            controller.initialize()
            step()
            controller.perform(RuntimeOperation.Start)
            step()
            assertTrue(controller.state.value is RuntimeState.Running)

            installer.onUpdate = { controller.stop() }
            controller.perform(RuntimeOperation.Update)
            step()

            assertEquals("the update itself still runs", 1, installer.updateCalls.size)
            assertFalse("a maintenance operation must not restart after Stop", controller.state.value is RuntimeState.Running)
            assertFalse(controller.state.value is RuntimeState.Starting)
            assertEquals(RuntimeState.Stopped, controller.state.value)
        }
}
