import kotlinx.coroutines.*
import kotlinx.serialization.*
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import java.lang.management.ManagementFactory

private val KS_JSON = Json { encodeDefaults = false }
private fun systemNanoTime() = System.nanoTime()
private object DebugTrace {
    fun start() = 0L
    fun event(category: String, message: () -> String) = Unit
}

@Serializable
private data class SampleBook(val bookUrl: String, val name: String, val author: String, val intro: String)

private suspend fun previous(rows: List<ChapterListEntry>): String {
    val context = currentCoroutineContext()
    return buildJsonArray {
        rows.forEach { ch ->
            context.ensureActive()
            add(buildJsonObject {
                put("index", ch.index)
                put("title", ch.title)
                put("url", ch.url)
            })
        }
    }.toString()
}

private val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
private inline fun measure(label: String, expected: String, encode: () -> String) {
    repeat(4) { check(encode() == expected) }
    val times = mutableListOf<Long>()
    val allocations = mutableListOf<Long>()
    repeat(9) {
        val before = bean.currentThreadAllocatedBytes
        val start = System.nanoTime()
        val encoded = encode()
        times.add((System.nanoTime() - start) / 1000)
        allocations.add(bean.currentThreadAllocatedBytes - before)
        check(encoded == expected)
    }
    println("$label medianUs=${times.sorted()[4]} allocatedBytes=${allocations.sorted()[4]} utf8=${expected.encodeToByteArray().size}")
}

fun main() = runBlocking {
    val chapters = List(20000) { ChapterListEntry(it, "章节 $it\n\"🎧\u0000", "/a\\$it") }
    val books = List(5000) { SampleBook("/$it", "书$it", "作者", "简介".repeat(64)) }
    val serializer = ChapterListEntry.serializer()
    check(encodeBridgeList("chapters", 0, emptyList(), serializer) == "[]")
    val zero = listOf(ChapterListEntry(0, "", ""))
    check(encodeBridgeList("chapters", 0, zero, serializer) == previous(zero))
    val reference = previous(chapters)
    measure("tree", reference) { previous(chapters) }
    measure("direct", reference) { encodeBridgeList("chapters", 0, chapters, serializer) }
    val bookSerializer = SampleBook.serializer()
    val shelf = KS_JSON.encodeToString(ListSerializer(bookSerializer), books)
    measure("shelf", shelf) { encodeBridgeList("shelf", 0, books, bookSerializer) }
    val cancelled = launch {
        val job = currentCoroutineContext().job
        val rows = object : AbstractList<ChapterListEntry>() {
            override val size = chapters.size
            override fun get(index: Int): ChapterListEntry {
                check(index <= 10)
                if (index == 10) job.cancel()
                return chapters[index]
            }
        }
        encodeBridgeList("chapters", 0, rows, serializer)
        error("cancellation ignored")
    }
    cancelled.join()
    check(cancelled.isCancelled)
    println("PASS list encoding")
}
