package org.embasic.pdfeditor.workspace.desktop

import org.embasic.pdfeditor.workspace.*
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private var passed = 0
private fun scenario(name: String, test: () -> Unit) {
    test(); passed++; println("PASS: $name")
}
private inline fun <reified T : Throwable> reject(block: () -> Unit) {
    try { block() } catch (e: Throwable) { if (e is T) return else throw e }
    error("expected ${T::class.simpleName}")
}
fun main() {
    val dir = Files.createTempDirectory("embasic-admission-")
    val payload = byteArrayOf(0, 1, -1, 42)
    val file = dir.resolve("import.bin")
    val binding = SourceFileBinding("s", file)
    Files.write(file, payload)
    val expected = SourceRevision(MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it.toInt() and 255) }, 4)
    // Fixture page count is model metadata, not an inferred PDF page count.
    val export = EditorExportPlan.from(EditorHistory.start().dispatch(EditorAction.ImportSource(SourceDocumentRef("s", 1, expected), listOf("p"))).current)
    try {
        scenario("actual import revision, scoped same bytes, export revision match") {
            lateinit var escaped: InputStream
            val observed = DesktopSourceSnapshots.withImportedSource(binding, 4) { snapshot ->
                check(snapshot.sourceId == "s" && snapshot.revision == expected)
                escaped = snapshot.openStream()
                Files.write(file, byteArrayOf(7, 7, 7, 7))
                check(escaped.readAllBytes().contentEquals(payload))
                snapshot.revision
            }
            check(observed == expected); reject<IOException> { escaped.read() }
            Files.write(file, payload)
            DesktopSourceSnapshots.withVerifiedSources(export, listOf(binding)) { check(it.single().revision == observed) }
        }
        scenario("empty, oversized, blank ID and invalid budget reject") {
            Files.write(file, ByteArray(0))
            reject<IllegalArgumentException> { DesktopSourceSnapshots.withImportedSource(binding) { error("callback") } }
            Files.write(file, payload)
            reject<IllegalArgumentException> { DesktopSourceSnapshots.withImportedSource(binding, 3) { error("callback") } }
            reject<IllegalArgumentException> { DesktopSourceSnapshots.withImportedSource(binding.copy(sourceId = " ")) { error("callback") } }
            reject<IllegalArgumentException> { DesktopSourceSnapshots.withImportedSource(binding, Int.MAX_VALUE) { error("callback") } }
        }
        scenario("relative and non-normalized paths reject for both APIs") {
            for (path in listOf(Path.of("import.bin"), dir.resolve("./import.bin"))) {
                val b = binding.copy(path = path)
                reject<IllegalArgumentException> { DesktopSourceSnapshots.withImportedSource(b) { error("callback") } }
                reject<IllegalArgumentException> { DesktopSourceSnapshots.withVerifiedSources(export, listOf(b)) { error("callback") } }
            }
        }
        scenario("observed ancestor symlink rejects for both APIs") {
            val real = Files.createDirectory(dir.resolve("real")); Files.write(real.resolve("x"), payload)
            val link = Files.createSymbolicLink(dir.resolve("alias"), real)
            val b = binding.copy(path = link.resolve("x"))
            reject<IllegalArgumentException> { DesktopSourceSnapshots.withImportedSource(b) { error("callback") } }
            reject<IllegalArgumentException> { DesktopSourceSnapshots.withVerifiedSources(export, listOf(b)) { error("callback") } }
        }
        scenario("shared exact byte cap held across simultaneous import and export") {
            val large = dir.resolve("large.bin")
            java.io.RandomAccessFile(large.toFile(), "rw").use { it.setLength(DesktopSourceSnapshots.MAX_TOTAL_BYTES.toLong()) }
            val pool = Executors.newSingleThreadExecutor()
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            try {
                val future = pool.submit {
                    DesktopSourceSnapshots.withImportedSource(SourceFileBinding("large", large)) {
                        check(it.revision.byteLength == DesktopSourceSnapshots.MAX_TOTAL_BYTES.toLong())
                        entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
                    }
                }
                check(entered.await(10, TimeUnit.SECONDS))
                reject<IOException> { DesktopSourceSnapshots.withVerifiedSources(export, listOf(binding)) { error("callback") } }
                reject<IOException> { DesktopSourceSnapshots.withImportedSource(binding) { error("callback") } }
                release.countDown(); future.get(10, TimeUnit.SECONDS)
                DesktopSourceSnapshots.withVerifiedSources(export, listOf(binding)) { check(it.single().revision == expected) }
            } finally { release.countDown(); pool.shutdownNow(); check(pool.awaitTermination(10, TimeUnit.SECONDS)) }
        }
        scenario("four concurrent scopes admit; fifth rejects; capacity recovers") {
            val pool = Executors.newFixedThreadPool(4)
            val entered = CountDownLatch(4); val release = CountDownLatch(1)
            try {
                val futures = (1..4).map { pool.submit {
                    DesktopSourceSnapshots.withImportedSource(binding) {
                        entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
                    }
                } }
                check(entered.await(10, TimeUnit.SECONDS))
                reject<IOException> { DesktopSourceSnapshots.withVerifiedSources(export, listOf(binding)) { error("callback") } }
                release.countDown(); futures.forEach { it.get(10, TimeUnit.SECONDS) }
                DesktopSourceSnapshots.withImportedSource(binding) { check(it.revision == expected) }
            } finally { release.countDown(); pool.shutdownNow(); check(pool.awaitTermination(10, TimeUnit.SECONDS)) }
        }
        scenario("consumer exceptions, mismatched bytes and nested admission release capacity") {
            repeat(8) {
                reject<IOException> { DesktopSourceSnapshots.withImportedSource(binding) { throw IOException("consumer") } }
                Files.write(file, byteArrayOf(9, 9, 9, 9))
                reject<IllegalArgumentException> { DesktopSourceSnapshots.withVerifiedSources(export, listOf(binding)) { error("callback") } }
                Files.write(file, payload)
            }
            fun nested(depth: Int) {
                DesktopSourceSnapshots.withImportedSource(binding) {
                    if (depth == 4) reject<IOException> { DesktopSourceSnapshots.withImportedSource(binding) { error("callback") } }
                    else nested(depth + 1)
                }
            }
            nested(1); nested(1)
        }
        scenario("interruption before import does not consume admission") {
            Thread.currentThread().interrupt()
            try {
                reject<java.io.InterruptedIOException> { DesktopSourceSnapshots.withImportedSource(binding) { error("callback") } }
                check(Thread.currentThread().isInterrupted)
            } finally { Thread.interrupted() }
            DesktopSourceSnapshots.withImportedSource(binding) { check(it.revision == expected) }
        }
        println("RESULT: $passed/$passed PASS (isolated JVM source admission; no PDF parser)")
    } finally {
        Files.walk(dir).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }
}
