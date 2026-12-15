package pw.binom.serial.async

/**
 * Низкий уровень событийного слоя: цикл готовности над N дескрипторами.
 *
 * Тонкая обёртка над `serial_event.c`: регистрация интереса и блокирующее
 * ожидание. Ничего не знает ни про порты, ни про корутины — для тех, кто
 * хочет свой цикл (свой диспетчер, свой поток, свою логику таймаутов).
 *
 * Для корутин есть [SerialEventLoop]: он держит поток-цикл и таблицу
 * ожидающих.
 *
 * @see SerialEvents
 */
class SerialSelector : AutoCloseable {

    private val native: NativeEventLoop = createNativeEventLoop()

    private var closed = false

    /**
     * Поставить дескриптор на учёт с интересом [events].
     *
     * @throws IllegalStateException если уже стоит на учёте.
     */
    fun register(handle: Long, events: Int) {
        checkOpen()
        native.add(handle, events)
    }

    /** Сменить интерес уже учтённого дескриптора. */
    fun update(handle: Long, events: Int) {
        checkOpen()
        native.update(handle, events)
    }

    /** Снять дескриптор с учёта. Идемпотентно. */
    fun unregister(handle: Long) {
        checkOpen()
        native.remove(handle)
    }

    /**
     * Блокирующее ожидание готовности в вызывные буферы.
     *
     * Буферы передаются снаружи, потому что цикл [SerialEventLoop] крутится
     * часто и аллокация на каждую итерацию ihm бы дорогостояла.
     *
     * @param timeoutMs мс; < 0 — ждать без ограничения, 0 — не ждать.
     * @return число заполненных записей, 0 — таймаут.
     */
    fun awaitInto(timeoutMs: Int, handles: LongArray, events: IntArray): Int {
        checkOpen()
        return native.wait(timeoutMs, handles, events)
    }

    /**
     * Блокирующее ожидание готовности.
     *
     * @param timeoutMs мс; < 0 — ждать без ограничения, 0 — не ждать.
     * @return готовності; пустой список — таймаут.
     */
    fun await(timeoutMs: Int): List<SerialReady> {
        checkOpen()
        val handles = LongArray(DEFAULT_MAX)
        val events = IntArray(DEFAULT_MAX)
        val count = native.wait(timeoutMs, handles, events)
        if (count <= 0) return emptyList()
        return (0 until count).map { index -> readyAt(handles[index], events[index]) }
    }

    /**
     * Разбудить [await] из другого потока.
     *
     * Нужен после [register]/[update]: цикл мог заснуть до регистрации, и
     * готовность по только что учтённому дескриптору потерялась бы до
     * следующего события линии.
     */
    fun wakeup() {
        if (closed) return
        native.wakeup()
    }

    override fun close() {
        if (closed) return
        closed = true
        native.close()
    }

    private fun checkOpen() {
        check(!closed) { "SerialSelector закрыт" }
    }

    private companion object {
        /** Сколько готовностей за один вызов: столько же держит C-слой. */
        const val DEFAULT_MAX = 64
    }
}

/** Распаковать маску C-слоя в [SerialReady]. */
internal fun readyAt(handle: Long, mask: Int): SerialReady = SerialReady(
    handle = handle,
    readable = mask and SerialEvents.IN != 0,
    writable = mask and SerialEvents.OUT != 0,
    error = mask and SerialEvents.ERR != 0,
    hungUp = mask and SerialEvents.HUP != 0,
)
