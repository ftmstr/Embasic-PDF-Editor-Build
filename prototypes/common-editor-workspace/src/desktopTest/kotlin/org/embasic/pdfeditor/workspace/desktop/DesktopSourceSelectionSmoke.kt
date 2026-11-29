package org.embasic.pdfeditor.workspace.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private var passed = 0
private fun scenario(name: String, run: () -> Unit) {
    run(); passed++; println("PASS: $name")
}
private inline fun <reified T : Throwable> reject(run: () -> Unit) {
    try { run() } catch (e: Throwable) { if (e is T) return else throw e }
    error("expected ${T::class.simpleName}")
}
fun main() {
    val dir = Files.createTempDirectory("embasic-selection-")
    val path = dir.resolve("source.bin")
    val saved = dir.resolve("saved.bin")
    val payload = byteArrayOf(1, 2, 3, 4)
    val binding = SourceFileBinding("s", path)
    Files.write(path, payload)
    try {
        scenario("selected scope consumes actual bytes once") {
            DesktopSourceSnapshots.withSelectedSource(binding) { selected ->
                check(selected.sourceId == "s")
                selected.withSnapshot { snapshot ->
                    check(snapshot.sourceId == "s")
                    snapshot.openStream().use { check(it.readAllBytes().contentEquals(payload)) }
                }
                reject<IllegalStateException> { selected.withSnapshot { error("second callback") } }
            }
        }
        scenario("same-length same-content replacement after selection rejected") {
            DesktopSourceSnapshots.withSelectedSource(binding) { selected ->
                Files.move(path, saved)
                try {
                    Files.write(path, payload)
                    Files.setLastModifiedTime(path, Files.getLastModifiedTime(saved))
                    reject<IllegalArgumentException> { selected.withSnapshot { error("replacement callback") } }
                    reject<IllegalStateException> { selected.withSnapshot { error("retry callback") } }
                } finally { Files.deleteIfExists(path); Files.move(saved, path) }
            }
        }
        scenario("same-object metadata change after selection rejected") {
            val originalTime = Files.getLastModifiedTime(path)
            DesktopSourceSnapshots.withSelectedSource(binding) { selected ->
                Files.write(path, byteArrayOf(4, 3, 2, 1))
                Files.setLastModifiedTime(path, FileTime.fromMillis(originalTime.toMillis() + 5000))
                reject<IllegalArgumentException> { selected.withSnapshot { error("modified callback") } }
            }
            Files.write(path, payload)
        }
        scenario("removed selected path rejected") {
            DesktopSourceSnapshots.withSelectedSource(binding) { selected ->
                Files.move(path, saved)
                try { reject<IOException> { selected.withSnapshot { error("missing callback") } } }
                finally { Files.move(saved, path) }
            }
        }
        scenario("escaped selection expires without acquisition") {
            val escaped = DesktopSourceSnapshots.withSelectedSource(binding) { it }
            reject<IllegalStateException> { escaped.withSnapshot { error("escaped callback") } }
            DesktopSourceSnapshots.withImportedSource(binding) { check(it.revision.byteLength == 4L) }
        }
        scenario("selection and snapshot consumer failure expire handles") {
            lateinit var escaped: SelectedSource
            lateinit var stream: java.io.InputStream
            reject<IOException> {
                DesktopSourceSnapshots.withSelectedSource(binding) { selected ->
                    escaped = selected
                    selected.withSnapshot { snapshot -> stream = snapshot.openStream(); throw IOException("consumer") }
                }
            }
            reject<IllegalStateException> { escaped.withSnapshot { error("escaped callback") } }
            reject<IOException> { stream.read() }
            reject<IOException> { DesktopSourceSnapshots.withSelectedSource(binding) { throw IOException("selection") } }
            DesktopSourceSnapshots.withImportedSource(binding) { check(it.revision.byteLength == 4L) }
        }
        scenario("cross-thread selection capture rejected without consuming owner capability") {
            val pool = Executors.newSingleThreadExecutor()
            try {
                DesktopSourceSnapshots.withSelectedSource(binding) { selected ->
                    pool.submit { reject<IllegalStateException> { selected.withSnapshot { error("cross thread") } } }.get(10, TimeUnit.SECONDS)
                    selected.withSnapshot { check(it.revision.byteLength == 4L) }
                }
            } finally { pool.shutdownNow(); check(pool.awaitTermination(10, TimeUnit.SECONDS)) }
        }
        scenario("uncaptured selections count toward common scope cap and release it") {
            fun nest(depth: Int) {
                DesktopSourceSnapshots.withSelectedSource(binding) {
                    if (depth == DesktopSourceSnapshots.MAX_ACTIVE_SCOPES) {
                        reject<IOException> { DesktopSourceSnapshots.withImportedSource(binding) { error("over cap") } }
                    } else nest(depth + 1)
                }
            }
            repeat(8) { nest(1) }
            DesktopSourceSnapshots.withImportedSource(binding) { check(it.revision.byteLength == 4L) }
        }
        println("RESULT: $passed/$passed PASS (isolated JVM selection scope; no PDF parser)")
    } finally {
        Files.walk(dir).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }
}
