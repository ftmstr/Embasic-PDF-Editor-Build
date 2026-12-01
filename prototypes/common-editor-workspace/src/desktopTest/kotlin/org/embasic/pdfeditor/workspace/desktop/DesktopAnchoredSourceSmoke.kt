package org.embasic.pdfeditor.workspace.desktop

import java.nio.file.Files
import java.nio.file.Path

private fun reject(run: () -> Unit) {
    try { run() } catch (_: IllegalArgumentException) { return }
    error("changed ancestor accepted")
}

fun main() {
    val root = Files.createTempDirectory("embasic-anchored-")
    val data = byteArrayOf(1, 2, 3, 4)
    var passed = 0
    fun scenario(name: String, run: () -> Unit) {
        run(); passed++; println("PASS: $name")
    }
    try {
        scenario("replacement parent with original hard-linked leaf rejects") {
            val parent = Files.createDirectory(root.resolve("parent"))
            val leaf = Files.write(parent.resolve("source.bin"), data)
            val saved = root.resolve("old-parent")
            DesktopSourceSnapshots.withSelectedSource(SourceFileBinding("s", leaf)) { selected ->
                Files.move(parent, saved)
                Files.createDirectory(parent)
                Files.createLink(leaf, saved.resolve("source.bin"))
                try { reject { selected.withSnapshot { error("consumer invoked") } } }
                finally { Files.delete(leaf); Files.delete(parent); Files.move(saved, parent) }
            }
        }
        scenario("replacement grandparent with original parent and leaf rejects") {
            val outer = Files.createDirectory(root.resolve("outer"))
            val parent = Files.createDirectory(outer.resolve("parent"))
            val leaf = Files.write(parent.resolve("source.bin"), data)
            val saved = root.resolve("old-outer")
            DesktopSourceSnapshots.withSelectedSource(SourceFileBinding("s", leaf)) { selected ->
                Files.move(outer, saved)
                Files.createDirectory(outer)
                Files.move(saved.resolve("parent"), parent)
                try { reject { selected.withSnapshot { error("consumer invoked") } } }
                finally { Files.move(parent, saved.resolve("parent")); Files.delete(outer); Files.move(saved, outer) }
            }
        }
        scenario("unrelated sibling creation does not invalidate selected source") {
            val parent = Files.createDirectory(root.resolve("stable"))
            val leaf = Files.write(parent.resolve("source.bin"), data)
            DesktopSourceSnapshots.withSelectedSource(SourceFileBinding("s", leaf)) { selected ->
                Files.write(parent.resolve("sibling.bin"), data)
                selected.withSnapshot { snapshot -> snapshot.openStream().use { check(it.readAllBytes().contentEquals(data)) } }
            }
        }
        scenario("deep source path rejected before consumer") {
            var parent = root
            repeat(65) { parent = Files.createDirectory(parent.resolve("d")) }
            val leaf = Files.write(parent.resolve("source.bin"), data)
            reject { DesktopSourceSnapshots.withImportedSource(SourceFileBinding("s", leaf)) { error("consumer invoked") } }
        }
        scenario("64 repeated anchored selections release directory handles") {
            val leaf = Files.write(root.resolve("repeat.bin"), data)
            val fd = Path.of("/proc/self/fd")
            fun count() = Files.list(fd).use { it.count() }
            DesktopSourceSnapshots.withImportedSource(SourceFileBinding("s", leaf)) { it.openStream().use { input -> check(input.read() == 1) } }
            val before = count()
            repeat(64) {
                DesktopSourceSnapshots.withImportedSource(SourceFileBinding("s", leaf)) { snapshot ->
                    snapshot.openStream().use { check(it.readAllBytes().contentEquals(data)) }
                }
                DesktopSourceSnapshots.withSelectedSource(SourceFileBinding("s", leaf)) { /* no acquisition */ }
            }
            check(count() == before) { "directory handle count changed" }
        }
        println("RESULT: $passed/$passed PASS (isolated Linux JVM directory anchoring; no PDF parser)")
    } finally {
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }
}
