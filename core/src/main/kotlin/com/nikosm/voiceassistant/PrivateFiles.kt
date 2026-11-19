package com.nikosm.voiceassistant

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

/**
 * Files this application writes that may carry a credential, readable only by their owner.
 *
 * `JsonSettingsStore` has had this property since seam 7, for the reason stated there: the blob
 * holds provider keys and the RAG password, so the mode is on the file from birth rather than
 * applied after a window in which it is readable by anyone else. Three other writers were not
 * given the same treatment — a plain-text backup export (which carries the same keys unless the
 * user asked for redaction) and the three JSONL tool audits — and inherited the process umask
 * instead, commonly `0644`. In a traversable directory every local user could read them.
 *
 * The mode is POSIX. On a filesystem without POSIX attributes there is nothing to set; the write
 * still happens, exactly as before, rather than failing where the permission model does not
 * exist.
 */
internal val OWNER_ONLY_FILE: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")

/**
 * Create [path] if absent, and make sure an existing file is owner-only either way.
 *
 * The audits append to one path for the life of the installation, so tightening a file an older
 * release created with looser permissions is part of the job rather than a one-off migration.
 */
internal fun ensureOwnerOnlyFile(path: Path) {
    try {
        Files.createFile(path, PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE))
    } catch (_: FileAlreadyExistsException) {
        // An existing audit file: the mode below is what this call exists to correct.
    } catch (_: UnsupportedOperationException) {
        // Not a POSIX filesystem. Create it so the caller's append has a file; there is no mode.
        runCatching { Files.createFile(path) }
    }
    restrictToOwner(path)
}

/** Apply the owner-only mode where the filesystem has one; nowhere to apply it is not an error. */
internal fun restrictToOwner(path: Path) {
    runCatching { Files.setPosixFilePermissions(path, OWNER_ONLY_FILE) }
}

/**
 * Replace [path] with [bytes], atomically where the directory allows it and owner-only from the
 * first byte.
 *
 * A sibling temporary file is used for the same reason `JsonSettingsStore.write` uses one: the
 * rename stays on one filesystem, so a process killed mid-write leaves either the old file or
 * the new one, never a truncated export. The temporary file is what carries `0600`, and the
 * rename replaces a pre-existing destination's inode, so a loose mode on an old file does not
 * survive the write.
 */
internal fun writeOwnerOnlyFile(path: Path, bytes: ByteArray) {
    val target = path.toAbsolutePath()
    val directory = target.parent
    val temporary =
        try {
            if (directory != null) Files.createTempFile(directory, ".${target.fileName}.", ".tmp") else null
        } catch (_: IOException) {
            null
        }
    if (temporary == null) {
        // No writable sibling directory a temporary can be made in. Write directly and tighten
        // what was written; a missing parent still fails, which is the export's answer to a path
        // it cannot use.
        Files.write(target, bytes)
        restrictToOwner(target)
        return
    }
    try {
        restrictToOwner(temporary)
        Files.write(temporary, bytes)
        try {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        runCatching { Files.deleteIfExists(temporary) }
    }
}
