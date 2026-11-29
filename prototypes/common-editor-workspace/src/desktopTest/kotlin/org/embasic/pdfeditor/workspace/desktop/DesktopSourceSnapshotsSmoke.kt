package org.embasic.pdfeditor.workspace.desktop

import org.embasic.pdfeditor.workspace.*
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

private var passed = 0
private fun scenario(name: String, test: () -> Unit) {
    test(); passed++; println("PASS: $name")
}
private inline fun <reified T : Throwable> reject(block: () -> Unit) {
    try { block() } catch (e: Throwable) { if (e is T) return else throw e }
    error("expected ${T::class.simpleName}")
}
private fun revision(bytes: ByteArray) = SourceRevision(
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) },
    bytes.size.toLong(),
)
private fun plan(vararg sources: SourceDocumentRef): EditorExportPlan {
    var h = EditorHistory.start()
    for (source in sources) h = h.dispatch(EditorAction.ImportSource(source, List(source.pageCount) { "${source.id}-$it" }))
    return EditorExportPlan.from(h.current)
}
fun main() {
    val dir = Files.createTempDirectory("embasic-snapshot-test-")
    val payload = byteArrayOf(0, 1, -1, 42, 0)
    val other = byteArrayOf(8, 9, 10)
    val a = SourceDocumentRef("a", 1, revision(payload))
    val b = SourceDocumentRef("b", 1, revision(other))
    val pa = dir.resolve("a.bin")
    val pb = dir.resolve("b-ş.bin")
    val ba = SourceFileBinding("a", pa)
    val bb = SourceFileBinding("b", pb)
    fun reset() { Files.write(pa, payload); Files.write(pb, other) }
    try {
        reset()
        scenario("actual bytes and SHA-256 match; independent streams; source remains unchanged") {
            DesktopSourceSnapshots.withVerifiedSources(plan(a), listOf(ba), payload.size) { sources ->
                val s = sources.single(); check(s.revision == a.revision)
                s.openStream().use { input -> check(input.read() == 0); check(input.read() == 1); check(input.read() == 255) }
                s.openStream().use { check(it.readAllBytes().contentEquals(payload)) }
            }
            check(Files.readAllBytes(pa).contentEquals(payload))
        }
        scenario("actual source rewrite after capture does not alter consumed bytes") {
            DesktopSourceSnapshots.withVerifiedSources(plan(a), listOf(ba)) { sources ->
                Files.write(pa, byteArrayOf(1, 2, 3, 4, 5))
                sources.single().openStream().use { check(it.readAllBytes().contentEquals(payload)) }
            }; reset()
        }
        scenario("same-size changed source rejected before consumption") {
            Files.write(pa, byteArrayOf(1, 2, 3, 4, 5))
            reject<IllegalArgumentException> { DesktopSourceSnapshots.withVerifiedSources(plan(a), listOf(ba)) { error("consumer called") } }; reset()
        }
        scenario("truncation and growth reject before consumption") {
            for (size in listOf(0, 4, 6)) {
                Files.write(pa, ByteArray(size)); reject<IllegalArgumentException> {
                    DesktopSourceSnapshots.withVerifiedSources(plan(a), listOf(ba)) { error("consumer called") }
                }
            }; reset()
        }
        scenario("multi-source order and exact aggregate boundary") {
            DesktopSourceSnapshots.withVerifiedSources(plan(a,b), listOf(bb,ba), 8) { sources ->
                check(sources.map { it.sourceId } == listOf("a","b"))
                sources[1].openStream().use { check(it.readAllBytes().contentEquals(other)) }
            }
            reject<IllegalArgumentException> { DesktopSourceSnapshots.withVerifiedSources(plan(a,b), listOf(ba,bb), 7) { error("consumer called") } }
        }
        scenario("missing, duplicate and extra bindings rejected") {
            for (bindings in listOf(emptyList(), listOf(ba,ba), listOf(ba,bb))) reject<IllegalArgumentException> {
                DesktopSourceSnapshots.withVerifiedSources(plan(a), bindings) { error("consumer called") }
            }
        }
        scenario("missing imported revision and impossible byte budgets fail closed") {
            reject<IllegalArgumentException> { DesktopSourceSnapshots.withVerifiedSources(plan(a.copy(revision=null)), listOf(ba)) { error("consumer called") } }
            for (budget in listOf(0, -1, Int.MAX_VALUE)) reject<IllegalArgumentException> {
                DesktopSourceSnapshots.withVerifiedSources(plan(a), listOf(ba), budget) { error("consumer called") }
            }
            reject<IllegalArgumentException> { DesktopSourceSnapshots.withVerifiedSources(plan(a.copy(revision=SourceRevision("a".repeat(64), Long.MAX_VALUE))), listOf(ba)) { error("consumer called") } }
        }
        scenario("leaf symlink, directory and missing path rejected") {
            val link = dir.resolve("link"); Files.createSymbolicLink(link, pa)
            try {
                for (path in listOf(link, dir)) reject<IllegalArgumentException> {
                    DesktopSourceSnapshots.withVerifiedSources(plan(a), listOf(SourceFileBinding("a",path))) { error("consumer called") }
                }
                reject<IOException> { DesktopSourceSnapshots.withVerifiedSources(plan(a), listOf(SourceFileBinding("a",dir.resolve("missing")))) { error("consumer called") } }
            } finally { Files.delete(link) }
        }
        scenario("escaped handles and streams expire on success and consumer failure") {
            for (fail in listOf(false,true)) {
                lateinit var saved: VerifiedSourceBytes; lateinit var stream: InputStream
                val action = {
                    DesktopSourceSnapshots.withVerifiedSources(plan(a), listOf(ba)) { sources ->
                        saved=sources.single(); stream=saved.openStream(); check(stream.read()==0)
                        if (fail) throw IOException("consumer failure")
                    }
                }
                if (fail) reject<IOException> { action() } else action()
                reject<IllegalStateException> { saved.openStream() }
                reject<IOException> { stream.read() }
            }
        }
        scenario("stream close and zero-length/bounds/EOF semantics") {
            DesktopSourceSnapshots.withVerifiedSources(plan(a), listOf(ba)) { sources ->
                val input=sources.single().openStream(); val target=ByteArray(8)
                check(input.read(target, 0, 0)==0)
                reject<IndexOutOfBoundsException> { input.read(target, Int.MAX_VALUE, 1) }
                check(input.read(target, 2, 5)==5); check(target.copyOfRange(2,7).contentEquals(payload)); check(input.read()==-1)
                input.close(); reject<IOException> { input.read() }
            }
        }
        scenario("interrupted acquisition preserves interrupt and rejects callback") {
            Thread.currentThread().interrupt()
            try { reject<InterruptedIOException> { DesktopSourceSnapshots.withVerifiedSources(plan(a),listOf(ba)) { error("consumer called") } }; check(Thread.currentThread().isInterrupted) }
            finally { Thread.interrupted() }
        }
        scenario("actual OS read permission denial under unprivileged process") {
            Files.setPosixFilePermissions(pa, PosixFilePermissions.fromString("---------"))
            try {
                check(!Files.isReadable(pa)) { "permission test requires non-privileged process" }
                reject<IOException> { DesktopSourceSnapshots.withVerifiedSources(plan(a),listOf(ba)) { error("consumer called") } }
            } finally { Files.setPosixFilePermissions(pa, PosixFilePermissions.fromString("rw-------")) }
        }
        scenario("no staging artifacts or source modification by adapter") {
            repeat(64) { DesktopSourceSnapshots.withVerifiedSources(plan(a,b),listOf(ba,bb),8) { ss -> ss[0].openStream().use { check(it.readAllBytes().contentEquals(payload)) } } }
            check(Files.list(dir).use { it.count() } == 2L)
            check(Files.readAllBytes(pa).contentEquals(payload) && Files.readAllBytes(pb).contentEquals(other))
        }
        println("RESULT: $passed/$passed PASS (isolated desktop JVM filesystem smoke; no PDF parser)")
    } finally {
        Files.walk(dir).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }
}
