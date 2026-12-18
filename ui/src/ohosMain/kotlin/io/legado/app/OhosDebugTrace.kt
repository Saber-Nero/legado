package io.legado.app

import io.legado.app.constant.DebugTrace
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.utils.currentLocalOffsetMillis
import io.legado.app.utils.systemCurrentTimeMillis
import io.legado.app.utils.systemNanoTime
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/** 单写入者，排队清除时不会把旧记录重新写回。日志拥塞时丢弃事件，不阻塞业务。 */
internal class OhosDebugTrace(filesDir: String) : DebugTrace.Store {
    private val dir = "$filesDir/diagnostics".toPath()
    private val file = dir / "events.log"
    private val previous = dir / "events.1.log"
    private val fs = FileSystem.SYSTEM
    private val scope = CoroutineScope(SupervisorJob() + IoDispatcher)
    private val dropped = atomic(0)
    private val monitoring = atomic(false)
    private val foreground = atomic(false)
    private sealed interface Command
    private class Line(val time: Long, val value: String) : Command
    private class Read(val clear: Boolean, val result: CompletableDeferred<List<String>>) : Command
    private val queue = Channel<Command>(512)

    override fun append(event: String) {
        if (!queue.trySend(Line(systemCurrentTimeMillis(), event)).isSuccess) dropped.incrementAndGet()
    }

    override suspend fun recent(clear: Boolean): List<String> {
        val result = CompletableDeferred<List<String>>()
        queue.send(Read(clear, result))
        return result.await()
    }

    init {
        scope.launch {
            for (command in queue) {
                when (command) {
                    is Line -> runCatching { write(command) }.onFailure { dropped.incrementAndGet() }
                    is Read -> runCatching {
                        if (command.clear) {
                            fs.delete(previous)
                            fs.delete(file)
                            dropped.value = 0
                            emptyList()
                        } else {
                            listOf(previous, file).flatMap { path ->
                                if (!fs.exists(path)) emptyList()
                                else fs.read(path) { readUtf8() }.lines().filter { it.isNotBlank() }
                            }.takeLast(300).asReversed()
                        }
                    }.onSuccess { command.result.complete(it) }
                        .onFailure { command.result.completeExceptionally(it) }
                }
            }
        }
    }

    private fun write(line: Line) {
        val time = line.time
        val local = (time + currentLocalOffsetMillis()).mod(86_400_000L)
        fun digits(n: Long, size: Int = 2) = n.toString().padStart(size, '0')
        val clock = "${digits(local / 3600000)}:${digits(local / 60000 % 60)}:" +
            "${digits(local / 1000 % 60)}.${digits(local % 1000, 3)}"
        fs.createDirectories(dir)
        if ((fs.metadataOrNull(file)?.size ?: 0L) >= 512 * 1024) fs.atomicMove(file, previous)
        fs.appendingSink(file).buffer().use { sink ->
            val lost = dropped.getAndSet(0)
            if (lost > 0) sink.writeUtf8("$time $clock [APP] dropped=$lost\n")
            sink.writeUtf8("$time $clock ${line.value}\n")
        }
    }

    // initMainHandler 之后才允许投递。只保留一个在途探针，避免卡顿时积压。
    fun monitor() {
        if (!monitoring.compareAndSet(false, true)) return
        scope.launch {
            while (isActive) {
                delay(1000)
                if (!foreground.value) continue
                val start = systemNanoTime()
                withContext(mainDispatcher) { Unit }
                val ms = (systemNanoTime() - start) / 1_000_000
                if (ms >= 200 && foreground.value) append("[STALL] main_dispatch ms=$ms")
            }
        }
    }

    fun visibility(visible: Boolean) {
        foreground.value = visible
        append(if (visible) "[APP] foreground" else "[APP] background")
    }
}
