package pw.binom.serial.async

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import platform.posix.pthread_create
import platform.posix.pthread_join
import platform.posix.pthread_tVar

/**
 * POSIX: цикл в потоке pthread.
 *
 * ## Почему не kotlin.native.concurrent.Worker
 *
 * Worker — отдельная модель со своими очередями и `executeAfter`. Для одного
 * долгоживущего цикла, который почти всё время спит в `wait()`, pthread
 * проще и предсказуемее.
 *
 * ## Про прерывание
 *
 * `wait()` просыпается от `wakeup()` (pipe/event), поэтому прерывать поток
 * сигналом не нужно и небезопасно: сигнал может прилететь в момент удержания
 * внутренних блокировок рантайма. [interrupt] осознанно пуст — цикл выходит
 * по флагу закрытия.
 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun createLoopThread(body: () -> Unit): LoopThread =
    object : LoopThread {
        /** Ссылка на тело цикла: держим, пока поток жив. */
        private val ref = StableRef.create(body)

        /**
         * `pthread_t` в нативной куче: `memScoped` освободил бы его при выходе
         * из `start()`, а поток к тому моменту ещё работал бы.
         */
        private val handle = nativeHeap.alloc<pthread_tVar>()

        override fun start() {
            pthread_create(
                handle.ptr,
                null,
                staticCFunction { arg: COpaquePointer? ->
                    val fn = arg!!.asStableRef<() -> Unit>().get()
                    fn()
                    null
                },
                ref.asCPointer(),
            )
        }

        override fun interrupt() {
            // Осознанно пусто: см. KDoc.
        }

        override fun join(timeoutMs: Long) {
            runCatching { pthread_join(handle.value, null) }
        }
    }
