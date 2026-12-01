package io.cocode.app.runtime.storage

import java.io.File

object SharedStorageLayout {
    const val GUEST_HOME = "/root"
    const val GUEST_PROJECTS = "/root/projects"
    const val GUEST_PRIVATE_PROJECTS = "/root/projects-private"
    const val README = "README.txt"

    fun projectsDir(hostRoot: File) = File(hostRoot, "projects")

    fun mountPointsFor(home: File, binds: GuestBinds): List<File> =
        buildList {
            add(File(home, "projects"))
            if (binds.privateProjectsHostPath != null) add(File(home, "projects-private"))
        }

    fun readme(): String =
        """
        CoCode shared projects

        projects/ is mapped to ~/projects when shared storage is on.
        ~/projects-private is the app's private workspace. When sharing is off, that workspace
        is mounted at ~/projects. Public project files stay here when you turn sharing off.
        Use the private workspace for projects that need symlinks or executable permissions.

        Agent configuration, credentials and sessions use the app's private home. Older opencode/,
        codex/ and claude/ folders here may still contain sensitive data.
        """.trimIndent() + "\n"
}
