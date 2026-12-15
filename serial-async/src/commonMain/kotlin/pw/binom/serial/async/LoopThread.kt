package pw.binom.serial.async

/**
 * Фоновый поток под цикл готовности.
 *
 * ## Почему expect/actual, а не kotlinx-coroutines
 *
 * Цикл `NativeEventLoop.wait()` блокирующий: он спит в epoll_wait/kqueue/
 * WaitForMultipleObjects, пока не придёт событие. Это не suspend-функция и
 * не станет ею — городить поверх корутинный диспетчер означало бы держать
 * поток, который всё равно блокируется.
 *
 * Поэтому цикл живёт в отдельном потоке, а корутины поверх него только ждут
 * готовности. Поток платформенный: на JVM `Thread`, на POSIX `pthread`,
 * на Windows `CreateThread`.
 */
internal interface LoopThread {
    fun start()

    /**
     * Попросить цикл остановиться.
     *
     * Сам цикл спит в `wait()`, поэтому прерывать его сигналом не нужно:
     * остановка приходит через [NativeEventLoop.wakeup] и флаг закрытия.
     */
    fun interrupt()

    fun join(timeoutMs: Long)
}

/** Создать поток под цикл. Платформенная реализация. */
internal expect fun createLoopThread(body: () -> Unit): LoopThread
