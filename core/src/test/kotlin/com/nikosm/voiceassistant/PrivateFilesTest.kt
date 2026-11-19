package com.nikosm.voiceassistant

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

/**
 * The owner-only rule for the files a local user could otherwise read: a plain-text backup export
 * (keys and passwords unless the user asked for redaction) and the three JSONL tool audits.
 *
 * The pre-created `0644` cases are the ones that matter: the process umask may already make a new
 * file private, so a test that only creates a file would pass by accident on a hardened machine.
 * Tightening an existing loose file is the behaviour that did not exist before and cannot be
 * produced by the environment.
 */
class PrivateFilesTest {

    private val temp: Path = Files.createTempDirectory("private-files-test-")

    @After
    fun removeTemp() {
        temp.toFile().deleteRecursively()
    }

    @Test
    fun `an export replaces an older file and is owner-only`() {
        val target = temp.resolve("celeste-backup.json")
        Files.writeString(target, "old")
        assumePosix(target)
        Files.setPosixFilePermissions(target, LOOSE)

        writeOwnerOnlyFile(target, "new".toByteArray())

        assertEquals("new", Files.readString(target))
        assertEquals("rw-------", mode(target))
    }

    @Test
    fun `a fresh export file is owner-only`() {
        assumePosix(temp)
        val target = temp.resolve("fresh-backup.json")

        writeOwnerOnlyFile(target, "secret".toByteArray())

        assertEquals("secret", Files.readString(target))
        assertEquals("rw-------", mode(target))
    }

    @Test
    fun `the command audit tightens an existing loose file before appending`() {
        val state = Files.createDirectory(temp.resolve("state-command"))
        val file = state.resolve(COMMAND_AUDIT_FILE)
        looselyCreated(file)

        appendCommandAudit(state, commandEntry(), StderrLogger)

        assertEquals("rw-------", mode(file))
        assertTrue(Files.readString(file).contains("\"result\":\"ok\""))
    }

    @Test
    fun `the MCP audit tightens an existing loose file before appending`() {
        val state = Files.createDirectory(temp.resolve("state-mcp"))
        val file = state.resolve(MCP_AUDIT_FILE)
        looselyCreated(file)

        appendMcpToolAudit(state, mcpEntry(), StderrLogger)

        assertEquals("rw-------", mode(file))
        assertTrue(Files.readString(file).contains("\"result\":\"ok\""))
    }

    @Test
    fun `the filesystem audit tightens an existing loose file before appending`() {
        val state = Files.createDirectory(temp.resolve("state-fs"))
        val file = state.resolve(FS_AUDIT_FILE)
        looselyCreated(file)

        appendFsToolAudit(state, fsEntry(), StderrLogger)

        assertEquals("rw-------", mode(file))
        assertTrue(Files.readString(file).contains("\"result\":\"ok\""))
    }

    private fun looselyCreated(file: Path) {
        Files.writeString(file, "")
        assumePosix(file)
        Files.setPosixFilePermissions(file, LOOSE)
    }

    private fun assumePosix(path: Path) =
        assumeTrue(
            "POSIX attributes are required",
            Files.getFileAttributeView(path, PosixFileAttributeView::class.java) != null,
        )

    private fun mode(path: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    private fun commandEntry() =
        CommandAuditEntry(
            timestamp = 1L,
            persona = "test",
            command = "echo hi",
            root = temp.toString(),
            exitCode = 0,
            timedOut = false,
            truncated = false,
            durationMs = 1L,
            result = "ok",
            confirmed = "user",
        )

    private fun mcpEntry() =
        McpToolAuditEntry(
            timestamp = 1L,
            persona = "test",
            server = "server",
            serverId = "server-id",
            operation = "mcp_echo",
            bytes = 0L,
            result = "ok",
            confirmed = "user",
        )

    private fun fsEntry() =
        FsToolAuditEntry(
            timestamp = 1L,
            persona = "test",
            operation = "read_file",
            path = temp.resolve("file.txt").toString(),
            relative = "file.txt",
            root = temp.toString(),
            bytes = 0L,
            result = "ok",
            confirmed = "n/a",
        )

    private companion object {
        val LOOSE = PosixFilePermissions.fromString("rw-r--r--")
    }
}
