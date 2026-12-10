package com.leo.bookself.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** library.json / 镜像文件的落盘回归：并发写不得产生半份内容或 `.tmp` 残留。 */
class AtomicJsonFileTest {

    @Test
    fun concurrentWritesLeaveOneCompletePayloadAndNoTempFiles() {
        val dir = Files.createTempDirectory("bookself-atomic").toFile()
        try {
            val target = File(dir, "library.json")
            val writers = 8
            val rounds = 20
            val payloads = (0 until writers).map { writer ->
                buildString {
                    append("{\"writer\":").append(writer).append(",\"data\":\"")
                    repeat(4000) { append((writer + it).toString(16).first()) }
                    append("\"}")
                }
            }
            val unique = payloads.toSet()
            val ready = CountDownLatch(writers)
            val start = CountDownLatch(1)
            val done = CountDownLatch(writers)
            val pool = Executors.newFixedThreadPool(writers)
            repeat(writers) { writer ->
                pool.execute {
                    ready.countDown()
                    start.await()
                    repeat(rounds) { AtomicJsonFile.write(target, payloads[writer]) }
                    done.countDown()
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            assertTrue(done.await(30, TimeUnit.SECONDS))
            pool.shutdownNow()

            val final = target.readText()
            assertTrue("final file must be one writer's complete payload", final in unique)
            val leftovers = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue("unique temp files must be cleaned up: $leftovers", leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun writeReplacesExistingFileWithoutDeletingItFirst() {
        val dir = Files.createTempDirectory("bookself-atomic-replace").toFile()
        try {
            val target = File(dir, "library.json")
            target.writeText("old")
            AtomicJsonFile.write(target, "new")
            assertEquals("new", target.readText())
            assertTrue(target.isFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
