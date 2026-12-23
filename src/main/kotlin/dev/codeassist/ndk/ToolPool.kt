package dev.codeassist.ndk

import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Runs a build's compilers side by side, and stops them when the build is cancelled. */
internal object ToolPool {

    /** What clang needs for an ordinary C++ file, with room to spare. */
    private const val MB_PER_COMPILER = 600L
    private const val MAX_WORKERS = 4
    private const val POLL_MS = 100L

    /**
     * Run [work] over [items], at most [workers] at a time. [onDone] is called on this thread, in the order the
     * items finish; once it answers false no further item starts, and those already running are waited for, since
     * what they produce is kept.
     *
     * [checkCanceled] is polled throughout and cancels by throwing: the tools still running are then killed, and
     * have ended by the time this returns, so none of them writes into a directory the next build is reading.
     */
    fun <T, R> run(
        items: List<T>,
        workers: Int,
        checkCanceled: () -> Unit,
        work: (T, ToolCancellation) -> R,
        onDone: (T, R) -> Boolean,
    ) {
        if (items.isEmpty()) return
        val pool = Executors.newFixedThreadPool(workers.coerceIn(1, items.size)) { r ->
            Thread(r, "ndk-compile").apply { isDaemon = true }
        }
        val finished = ExecutorCompletionService<Pair<T, R>>(pool)
        val cancellations = ArrayList<ToolCancellation>()
        var next = 0
        var running = 0
        var go = true
        fun start() {
            val item = items[next++]
            val cancellation = ToolCancellation().also { cancellations += it }
            finished.submit { try { item to work(item, cancellation) } finally { cancellation.finish() } }
            running++
        }
        try {
            while (true) {
                checkCanceled()
                while (go && next < items.size && running < workers.coerceAtLeast(1)) start()
                if (running == 0) return
                val done = finished.poll(POLL_MS, TimeUnit.MILLISECONDS) ?: continue
                running--
                val (item, result) = done.get()
                if (!onDone(item, result)) go = false
            }
        } finally {
            cancellations.forEach { it.cancel() }
            pool.shutdown()
            runCatching { pool.awaitTermination(5, TimeUnit.SECONDS) }
        }
    }

    /** How many compilers to run at once here: half the cores, and no more than the free memory holds. */
    fun workers(): Int = workersFor(Runtime.getRuntime().availableProcessors(), availableMb())

    fun workersFor(cores: Int, availableMb: Long?): Int {
        val byMemory = availableMb?.let { (it / MB_PER_COMPILER).toInt() } ?: 1
        return minOf(cores / 2, byMemory, MAX_WORKERS).coerceAtLeast(1)
    }

    /** `MemAvailable` in megabytes, or null where the kernel does not say. */
    private fun availableMb(): Long? = runCatching {
        Files.readAllLines(Paths.get("/proc/meminfo")).firstOrNull { it.startsWith("MemAvailable:") }
            ?.filter(Char::isDigit)?.toLong()?.div(1024)
    }.getOrNull()
}
