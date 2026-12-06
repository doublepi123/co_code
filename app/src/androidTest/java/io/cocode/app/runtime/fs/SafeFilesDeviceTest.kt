package io.cocode.app.runtime.fs

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

@RunWith(AndroidJUnit4::class)
class SafeFilesDeviceTest {
    @Test
    fun copyTreeStrictSkipsFilesystemUnixSocketOnAndroid() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.cacheDir, "sf-${System.nanoTime().toString(36)}").apply { mkdirs() }
        try {
            val source = File(root, "src").apply { mkdirs() }
            val tmpDir = File(source, "tmp").apply { mkdirs() }
            File(tmpDir, "keep.txt").writeText("keep")
            val socketFile = File(tmpDir, "socket")

            LocalSocket().use { socket ->
                socket.bind(LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            }

            val attrs =
                Files.readAttributes(
                    socketFile.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
            assertTrue("Expected filesystem socket to report isOther", attrs.isOther)

            val destination = File(root, "dst")
            copyTreeStrict(source, destination)

            assertEquals("keep", File(destination, "tmp/keep.txt").readText())
            assertFalse(Files.exists(File(destination, "tmp/socket").toPath(), LinkOption.NOFOLLOW_LINKS))
        } finally {
            deleteTree(root)
        }
    }
}
