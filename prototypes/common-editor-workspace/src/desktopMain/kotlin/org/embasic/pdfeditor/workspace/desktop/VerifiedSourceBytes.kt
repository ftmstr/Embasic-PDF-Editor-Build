package org.embasic.pdfeditor.workspace.desktop

import org.embasic.pdfeditor.workspace.EditorExportPlan
import org.embasic.pdfeditor.workspace.SourceRevision
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.OpenOption
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.BasicFileAttributeView
import java.security.MessageDigest

/** Paths are supplied by a trusted, user-authorized desktop file selection adapter. */
data class SourceFileBinding(val sourceId: String, val path: Path)

/** Owned RAM-only snapshot. Streams expire at the end of the synchronous consumer scope. */
class VerifiedSourceBytes internal constructor(
    val sourceId: String,
    val revision: SourceRevision,
    private var bytes: ByteArray,
) {
    private var active = true

    @Synchronized
    fun openStream(): InputStream {
        check(active) { "source snapshot expired" }
        return object : InputStream() {
            private var position = 0
            private var closed = false

            override fun read(): Int = synchronized(this@VerifiedSourceBytes) {
                ensureReadable()
                if (position == bytes.size) -1 else bytes[position++].toInt() and 0xff
            }

            override fun read(target: ByteArray, offset: Int, length: Int): Int = synchronized(this@VerifiedSourceBytes) {
                ensureReadable()
                if (offset < 0 || length < 0 || offset > target.size - length) throw IndexOutOfBoundsException()
                if (length == 0) 0 else if (position == bytes.size) -1 else {
                    val count = minOf(length, bytes.size - position)
                    bytes.copyInto(target, offset, position, position + count)
                    position += count
                    count
                }
            }

            override fun close() = synchronized(this@VerifiedSourceBytes) { closed = true }

            private fun ensureReadable() {
                if (closed || !active) throw IOException("source stream expired")
            }
        }
    }

    @Synchronized
    internal fun expire() {
        active = false
        bytes.fill(0)
        bytes = ByteArray(0)
    }
}

/** Single-use acquisition scope, owned by the selecting thread. Not an OS permission token. */
class SelectedSource internal constructor(
    val sourceId: String,
    private var acquire: (() -> VerifiedSourceBytes)?,
) {
    private val owner = Thread.currentThread()

    fun <T> withSnapshot(consume: (VerifiedSourceBytes) -> T): T {
        check(Thread.currentThread() === owner) { "selection thread mismatch" }
        val action = checkNotNull(acquire) { "selection expired or consumed" }
        acquire = null
        val snapshot = action()
        try {
            return consume(snapshot)
        } finally {
            snapshot.expire()
        }
    }

    internal fun expire() { acquire = null }
}

/**
 * Isolated desktop/JVM adapter, not a PDF parser or production permission broker.
 * Aggregate owned bytes per call are bounded; no temporary file is created.
 * Shared admission bounds owned arrays and active scopes in this JVM.
 * Caller must authorize paths and inspect actual PDF page counts.
 * Requires a SecureDirectoryStream provider; not native handle attestation or a coherent concurrent-writer snapshot.
 */
object DesktopSourceSnapshots {
    const val MAX_TOTAL_BYTES = 64 * 1024 * 1024
    const val MAX_ACTIVE_SCOPES = 4
    private const val MAX_PATH_COMPONENTS = 64
    private val admissionLock = Any()
    private var reservedBytes = 0L
    private var activeScopes = 0

    /** Measure actual imported bytes without inventing a page count. */
    fun <T> withImportedSource(
        binding: SourceFileBinding,
        maxTotalBytes: Int = MAX_TOTAL_BYTES,
        consume: (VerifiedSourceBytes) -> T,
    ): T {
        return withSelectedSource(binding, maxTotalBytes) { it.withSnapshot(consume) }
    }

    /**
     * Trusted caller supplies the user-selected path. Hold the read-only channel and
     * reservation through the synchronous selection scope; no path reopen on capture.
     * Path metadata checks are observations, not an atomic handle-to-path attestation.
     */
    fun <T> withSelectedSource(
        binding: SourceFileBinding,
        maxTotalBytes: Int = MAX_TOTAL_BYTES,
        consume: (SelectedSource) -> T,
    ): T {
        require(binding.sourceId.isNotBlank()) { "source ID must not be blank" }
        require(maxTotalBytes in 1..MAX_TOTAL_BYTES) { "invalid snapshot byte budget" }
        checkInterrupted()
        val before = attributes(binding.path)
        require(before.isRegularFile && before.fileKey() != null) { "unsupported source file identity" }
        require(before.size() in 1..maxTotalBytes.toLong()) { "snapshot byte budget exceeded" }
        return withReservation(before.size()) {
            withAnchoredChannel(binding.path, before) { channel, verify ->
                verify()
                require(channel.size() == before.size()) { "source length changed" }
                val selected = SelectedSource(binding.sourceId) {
                    captureOpen(binding.sourceId, before, channel, null, verify)
                }
                try {
                    checkInterrupted()
                    consume(selected)
                } finally {
                    selected.expire()
                }
            }
        }
    }

    /** Fail fast; never hold the lock during I/O or callback. */
    private fun <T> withReservation(byteCount: Long, block: () -> T): T {
        checkInterrupted()
        synchronized(admissionLock) {
            if (activeScopes >= MAX_ACTIVE_SCOPES || byteCount > MAX_TOTAL_BYTES - reservedBytes) {
                throw IOException("snapshot capacity unavailable")
            }
            reservedBytes += byteCount
            activeScopes++
        }
        try {
            return block()
        } finally {
            synchronized(admissionLock) {
                reservedBytes -= byteCount
                activeScopes--
            }
        }
    }

    fun <T> withVerifiedSources(
        plan: EditorExportPlan,
        bindings: List<SourceFileBinding>,
        maxTotalBytes: Int = MAX_TOTAL_BYTES,
        consume: (List<VerifiedSourceBytes>) -> T,
    ): T {
        require(maxTotalBytes in 1..MAX_TOTAL_BYTES) { "invalid snapshot byte budget" }
        val expected = plan.sources
        val entries = bindings.toList()
        val paths = entries.associateBy { it.sourceId }
        require(paths.size == entries.size && paths.keys == expected.map { it.id }.toSet()) {
            "source binding set mismatch"
        }
        var remaining = maxTotalBytes.toLong()
        for (source in expected) {
            val revision = requireNotNull(source.revision) { "missing imported source revision" }
            require(revision.byteLength <= remaining) { "snapshot byte budget exceeded" }
            remaining -= revision.byteLength
        }
        return withReservation(maxTotalBytes.toLong() - remaining) {
            val acquired = ArrayList<VerifiedSourceBytes>(expected.size)
            try {
                for (source in expected) {
                    checkInterrupted()
                    val revision = source.revision!!
                    acquired.add(capture(source.id, paths.getValue(source.id).path, revision.byteLength, revision))
                }
                // Byte identity is measured here; the imported page count is not parsed here.
                plan.requireMatchingSourceRevisions(expected.zip(acquired).map { (source, snapshot) ->
                    source.copy(revision = snapshot.revision)
                })
                checkInterrupted()
                consume(acquired.toList())
            } finally {
                acquired.forEach { it.expire() }
            }
        }
    }

    private fun capture(id: String, path: Path, length: Long, expected: SourceRevision?): VerifiedSourceBytes {
        val before = attributes(path)
        require(before.isRegularFile && before.fileKey() != null) { "unsupported source file identity" }
        require(before.size() == length) { "source length changed" }
        var captured: VerifiedSourceBytes? = null
        try {
            return withAnchoredChannel(path, before) { channel, verify ->
                captureOpen(id, before, channel, expected, verify).also { captured = it }
            }
        } catch (failure: Throwable) {
            captured?.expire()
            throw failure
        }
    }

    private fun requireSameSelection(before: BasicFileAttributes, after: BasicFileAttributes) {
        require(after.isRegularFile && before.fileKey() == after.fileKey() &&
            before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime()) {
            "source selection changed"
        }
    }

    /**
     * Open each directory relative to a live directory handle, refusing links and unsupported
     * providers. Keep the bounded chain alive for the synchronous scope. Compare observed
     * directory identities and leaf metadata at read boundaries; no atomic leaf attestation.
     */
    private fun <T> withAnchoredChannel(
        path: Path, before: BasicFileAttributes,
        consume: (SeekableByteChannel, () -> Unit) -> T,
    ): T {
        val root = requireNotNull(path.root)
        val identities = ArrayList<Pair<Path, Any>>()
        fun readNamed(named: Path): BasicFileAttributes =
            Files.readAttributes(named, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        fun requireDirectory(named: Path, key: Any) {
            val observed = readNamed(named)
            require(observed.isDirectory && observed.fileKey() == key) { "source ancestor changed" }
        }
        fun walk(dir: SecureDirectoryStream<Path>, named: Path, index: Int): T {
            checkInterrupted()
            val attrs = dir.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes()
            val key = requireNotNull(attrs.fileKey()) { "unsupported directory identity" }
            require(attrs.isDirectory) { "unsupported source ancestor" }
            requireDirectory(named, key)
            identities.add(named to key)
            if (index < path.nameCount - 1) {
                val part = path.getName(index)
                return dir.newDirectoryStream(part, LinkOption.NOFOLLOW_LINKS).use { child ->
                    walk(child, named.resolve(part), index + 1)
                }
            }
            val leaf = path.fileName
            val verify = {
                for ((ancestor, identity) in identities) requireDirectory(ancestor, identity)
                requireSameSelection(before, dir.getFileAttributeView(
                    leaf, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS,
                ).readAttributes())
                requireSameSelection(before, readNamed(path))
            }
            verify()
            val options = setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            return dir.newByteChannel(leaf, options).use { channel ->
                verify()
                consume(channel, verify)
            }
        }
        return Files.newDirectoryStream(root).use { opened ->
            val secure = opened as? SecureDirectoryStream<Path>
                ?: throw IOException("secure directory provider unavailable")
            walk(secure, root, 0)
        }
    }

    private fun captureOpen(
        id: String, before: BasicFileAttributes, channel: SeekableByteChannel, expected: SourceRevision?,
        verify: () -> Unit,
    ): VerifiedSourceBytes {
        checkInterrupted()
        verify()
        val length = before.size()
        require(channel.size() == length) { "source length changed" }
        val bytes = ByteArray(length.toInt())
        var transferred = false
        try {
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                checkInterrupted()
                if (channel.read(buffer) <= 0) throw IOException("incomplete source snapshot")
            }
            if (channel.read(ByteBuffer.allocate(1)) != -1 || channel.size() != length) {
                throw IOException("source length changed during read")
            }
            verify()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = "0123456789abcdef"
            val fingerprint = buildString(64) {
                for (byte in digest) {
                    val value = byte.toInt() and 0xff
                    append(hex[value ushr 4]); append(hex[value and 15])
                }
            }
            val actual = SourceRevision(fingerprint, bytes.size.toLong())
            require(expected == null || actual == expected) { "source revision changed" }
            val snapshot = VerifiedSourceBytes(id, actual, bytes)
            transferred = true
            return snapshot
        } finally {
            if (!transferred) bytes.fill(0)
        }
    }

    /** Preliminary observed metadata check before reservation and anchored open. */
    private fun attributes(path: Path): BasicFileAttributes {
        require(path.isAbsolute && path == path.normalize()) { "ambiguous source path" }
        require(path.nameCount in 1..MAX_PATH_COMPONENTS) { "unsupported source path depth" }
        var parent = path.parent
        while (parent != null) {
            val attrs = Files.readAttributes(parent, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            require(attrs.isDirectory && !attrs.isSymbolicLink) { "unsupported source ancestor" }
            parent = parent.parent
        }
        return Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("source acquisition interrupted")
    }
}
