package nnomm.core

import java.nio.file.*
import java.nio.file.attribute.*
import kotlin.io.path.*
import kotlin.test.assertFailsWith
import nnomm.core.io.real.DiskCrash
import nnomm.core.io.real.DiskFaults
import nnomm.core.io.real.TransactionBatch
import nnomm.core.io.real.json
import org.junit.Assume.assumeTrue

/** Set this to a writable folder on another volume to run the cross-device tests anywhere. */
private const val OTHER_VOLUME = "NNOMM_TEST_OTHER_VOLUME"

/** Snapshot small game trees and journals so an unexpected recovery cannot pass unnoticed. */
internal fun recoverySnapshot(root: Path) =
    Files.walk(root).use { paths ->
        paths
            .filter { it.isRegularFile() }
            .toList()
            .associate { root.relativize(it).toString() to it.readBytes().toList() }
    }

/** Runs [action] and fails unless the simulated crash at [at] really interrupted it. */
internal suspend fun interruptDisk(at: (String) -> Boolean, action: suspend () -> Unit) {
    DiskFaults.step = { if (at(it)) throw DiskCrash() }
    try {
        assertFailsWith<DiskCrash>("The simulated crash did not happen") { action() }
    } finally {
        DiskFaults.step = {}
    }
}

/** Journals are JSON, so compare decoded paths: Windows separators are escaped in the text. */
internal fun hasJournal(folder: Path, target: Path? = null): Boolean =
    folder.isDirectory() &&
        folder.listDirectoryEntries("*.txn").any { journal ->
            target == null ||
                json.decodeFromString<TransactionBatch>(journal.readText()).changes.any {
                    Path.of(it.target) == target
                }
        }

/** An existing folder on another volume than [here]. Reports the test as skipped without one. */
internal fun requireOtherVolume(here: Path): Path {
    val configured = System.getenv(OTHER_VOLUME)?.takeIf { it.isNotBlank() }?.let(Path::of)
    if (configured != null) {
        // A wrong setting must not turn into a skip.
        check(crossesVolumes(configured, here)) {
            "$OTHER_VOLUME=$configured is on the same volume as $here"
        }
        return configured
    }
    val found =
        listOf(Path.of("/dev/shm"), Path.of(System.getProperty("java.io.tmpdir"))).firstOrNull {
            it.isDirectory() && it.isWritable() && crossesVolumes(it, here)
        }
    val reason = "No second volume. Set $OTHER_VOLUME to a writable folder on another volume."
    if (found == null) println("SKIPPED: $reason")
    assumeTrue(reason, found != null)
    return found!!
}

/** Asks the file system itself: a rename between two volumes cannot be atomic. */
private fun crossesVolumes(from: Path, to: Path): Boolean {
    val source = Files.createTempFile(from, "nnomm-volume-", ".tmp")
    val target = to.resolve(source.name)
    try {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
        return false
    } catch (_: AtomicMoveNotSupportedException) {
        return true
    } finally {
        source.deleteIfExists()
        target.deleteIfExists()
    }
}

/** Refuses new files directly in [folder], not in its subfolders. Call the result to undo it. */
internal fun denyNewFiles(folder: Path): () -> Unit {
    Files.getFileAttributeView(folder, PosixFileAttributeView::class.java)?.let { posix ->
        val before = posix.readAttributes().permissions()
        posix.setPermissions(PosixFilePermissions.fromString("r-x------"))
        return { posix.setPermissions(before) }
    }
    val acl =
        checkNotNull(Files.getFileAttributeView(folder, AclFileAttributeView::class.java)) {
            "$folder supports neither POSIX permissions nor access control lists"
        }
    val before = acl.acl
    val deny =
        AclEntry.newBuilder()
            .setType(AclEntryType.DENY)
            .setPrincipal(acl.owner)
            .setPermissions(AclEntryPermission.ADD_FILE)
            .build()
    acl.acl = listOf(deny) + before
    return { acl.acl = before }
}

/** Root and some file systems ignore permissions. Reports the test as skipped there. */
internal fun requireDeniableWrites(folder: Path) {
    val allow = denyNewFiles(folder)
    val denied =
        try {
            Files.createTempFile(folder, "nnomm-denied-", ".tmp").deleteExisting()
            false
        } catch (_: java.nio.file.AccessDeniedException) {
            true
        } finally {
            allow()
        }
    val reason = "This account can write to $folder even without permission (root?)."
    if (!denied) println("SKIPPED: $reason")
    assumeTrue(reason, denied)
}
