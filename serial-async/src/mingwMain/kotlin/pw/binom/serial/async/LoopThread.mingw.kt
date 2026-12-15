package pw.binom.serial.async

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.staticCFunction
import platform.windows.CloseHandle
import platform.windows.CreateThread
import platform.windows.HANDLE
import platform.windows.INFINITE
import platform.windows.WaitForSingleObject

/**
 * Windows: цикл в нативном потоке через Win32 `CreateThread`.
 *
 * ## Почему не pthread
 *
 * `platform.posix` на mingw нет, а `WaitForSingleObject`/`CreateThread` дают
 * ровно то же: отдельный поток и ожидание его завершения. `HANDLE` — не
 * `pthread_t`, поэтому закрывается `CloseHandle`, иначе дескриптор утекает.
 *
 * ## Про таймаут
 *
 * В отличие от POSIX-версии, где `pthread_join` ждёт вечно, здесь
 * `join(timeoutMs)` соблюдает таймаут. `timeoutMs <= 0` означает «ждать
 * бесконечно» — поведение POSIX сохранено для тех, кто так вызывает.
 *
 * ## Про прерывание
 *
 * [interrupt] осознанно пуст: цикл просыпается через `wakeup()`, поэтому
 * `TerminateThread` не нужен и опасен — он не даёт потоку освободить ресурсы.
 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun createLoopThread(body: () -> Unit): LoopThread =
    object : LoopThread {
        /** Ссылка на тело цикла: держим, пока поток жив. */
        private val ref = StableRef.create(body)

        /** Хэндл потока. `null`, пока не запущен или уже закрыт. */
        private var handle: HANDLE? = null

        override fun start() {
            handle = CreateThread(
                // lpThreadAttributes =
                null,
                // dwStackSize =
                0uL,
                // lpStartAddress =
                staticCFunction { arg: COpaquePointer? ->
                    val fn = arg!!.asStableRef<() -> Unit>().get()
                    fn()
                    0u
                },
                // lpParameter =
                ref.asCPointer(),
                // dwCreationFlags =
                0u,
                // lpThreadId =
                null,
            )
        }

        override fun interrupt() {
            // Осознанно пусто: см. KDoc.
        }

        override fun join(timeoutMs: Long) {
            val h = handle ?: return
            val timeout = if (timeoutMs <= 0L) INFINITE else timeoutMs.toUInt()
            WaitForSingleObject(h, timeout)
            // Закрываем всегда: даже по таймауту поток живёт сам по себе, а
            // наш хэндл больше не нужен. Иначе утечка на каждый поток.
            CloseHandle(h)
            handle = null
        }
    }
