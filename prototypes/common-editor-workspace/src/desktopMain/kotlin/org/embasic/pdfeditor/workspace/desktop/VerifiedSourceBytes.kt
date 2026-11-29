package org.embasic.pdfeditor.workspace.desktop

import org.embasic.pdfeditor.workspace.EditorExportPlan
import org.embasic.pdfeditor.workspace.SourceRevision
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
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
 * No claim of secure ancestor traversal or coherent snapshot of concurrent writers.
 */
object DesktopSourceSnapshots {
    const val MAX_TOTAL_BYTES = 64 * 1024 * 1024
    const val MAX_ACTIVE_SCOPES = 4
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
            FileChannel.open(binding.path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                requireSameSelection(binding.path, before)
                require(channel.size() == before.size()) { "source length changed" }
                val selected = SelectedSource(binding.sourceId) {
                    captureOpen(binding.sourceId, binding.path, before, channel, null)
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
            return FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                captureOpen(id, path, before, channel, expected).also { captured = it }
            }
        } catch (failure: Throwable) {
            captured?.expire()
            throw failure
        }
    }

    private fun requireSameSelection(path: Path, before: BasicFileAttributes) {
        val after = attributes(path)
        require(after.isRegularFile && before.fileKey() == after.fileKey() &&
            before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime()) {
            "source selection changed"
        }
    }

    private fun captureOpen(
        id: String, path: Path, before: BasicFileAttributes, channel: FileChannel, expected: SourceRevision?,
    ): VerifiedSourceBytes {
        checkInterrupted()
        requireSameSelection(path, before)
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
            requireSameSelection(path, before)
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

    /** Reject ambiguous paths and observed symlink ancestors; not race-free traversal. */
    private fun attributes(path: Path): BasicFileAttributes {
        require(path.isAbsolute && path == path.normalize()) { "ambiguous source path" }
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
