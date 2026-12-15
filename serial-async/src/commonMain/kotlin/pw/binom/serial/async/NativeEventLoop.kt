package pw.binom.serial.async

/**
 * Нативный цикл готовности: обёртка над `serial_event.c`.
 *
 * На нативе это cinterop-вызовы того же C, на JVM — FFM-даунколлы в
 * `libserialevent`. Контракт один, поэтому и интерфейс общий.
 *
 * ## Почему интерфейс + expect-фабрика, а не expect class
 *
 * `expect class` с конструктором требует точного совпадения сигнатур в actual
 * (включая `actual constructor`), и любое расхождение даёт невнятное
 * «Declaration must be marked with 'actual'». Интерфейс в commonMain плюс
 * платформенная фабрика — та же задача без этого класса ошибок.
 *
 * ## Потоки
 *
 * [add]/[update]/[remove] зовутся из корутин, [wait] — из потока-цикла.
 * Внутренняя синхронизация есть в C-слое (мьютекс на Windows, атомарность
 * epoll/kqueue на POSIX); здесь её нет намеренно.
 */
internal interface NativeEventLoop : AutoCloseable {

    /** Поставить дескриптор на учёт с интересом [events]. */
    fun add(handle: Long, events: Int)

    /** Сменить интерес уже учтённого дескриптора. */
    fun update(handle: Long, events: Int)

    /** Снять с учёта. Идемпотентно. */
    fun remove(handle: Long)

    /**
     * Ждать готовности, заполняя [handles]/[events].
     *
     * @param timeoutMs мс; < 0 — ждать без ограничения, 0 — не ждать.
     * @return число заполненных записей, 0 — таймаут, < 0 — ошибка.
     */
    fun wait(timeoutMs: Int, handles: LongArray, events: IntArray): Int

    /** Разбудить [wait] из другого потока. */
    fun wakeup()
}

/** Создать нативный цикл. Платформенная реализация. */
internal expect fun createNativeEventLoop(): NativeEventLoop
