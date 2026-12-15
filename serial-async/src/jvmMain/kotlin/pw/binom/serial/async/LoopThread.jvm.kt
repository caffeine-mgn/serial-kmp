package pw.binom.serial.async

/**
 * JVM: цикл в обычном `Thread`.
 *
 * Поток демон, чтобы не держать процесс живым после закрытия цикла.
 * `interrupt` бьёт по `Thread.sleep`/`wait` внутри цикла; сам `wait()`
 * прерывается `wakeup()` — поэтому в закрытии сначала взводится флаг, потом
 * зовётся `wakeup`, и только затем `interrupt`.
 */
internal actual fun createLoopThread(body: () -> Unit): LoopThread =
    object : LoopThread {
        private val thread = Thread(body, "serial-event").apply { isDaemon = true }

        override fun start() = thread.start()

        override fun interrupt() {
            thread.interrupt()
        }

        override fun join(timeoutMs: Long) {
            thread.join(timeoutMs)
        }
    }
