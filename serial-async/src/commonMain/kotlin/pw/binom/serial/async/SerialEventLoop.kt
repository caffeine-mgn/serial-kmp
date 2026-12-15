package pw.binom.serial.async

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import pw.binom.serial.SerialPort
import kotlin.coroutines.resume

/**
 * Событийный доступ к COM-портам: один цикл готовности на все порты.
 *
 * ## Зачем
 *
 * Блокирующий [SerialPort.read] с таймаутом годится для одного порта. Как
 * только портов много, «спать по очереди» значит терять время: каждый порт
 * ждёт свой таймаут, даже когда данные пришли по другому. Здесь один поток
 * спит в `epoll`/`kqueue`/`WaitCommEvent` на всех портах сразу, а корутины
 * только ждут готовности.
 *
 * ## Почему два потока, а не один
 *
 * Поток-цикл выполняет `wait()` и не исполняет пользовательский код; корутины
 * живут на [kotlinx.coroutines.Dispatchers.Default]. В одном потоке был бы
 * дедлок: поток уходит в `wait()` и не может возобновлять приостановленные
 * корутины.
 *
 * ## Отмена
 *
 * Снятие ожидания — не косметика: номер дескриптора переиспользуется ядром,
 * и без снятия регистрации новое событие будило бы уже мёртвую корутину.
 * Поэтому отмена снимает и самого ждушего, и регистрацию порта.
 *
 * @param name имя потока-цикла — видно в дампах и в профайлере.
 */
class SerialEventLoop(private val name: String = "serial-event") : AutoCloseable {

    private val selector = SerialSelector()

    /** Ожидающие по дескриптору. На один порт их может быть несколько. */
    private val waiters = HashMap<Long, MutableList<Waiter>>()

    /** Суммарный интерес, который сейчас стоит в цикле по дескриптору. */
    private val interestByHandle = HashMap<Long, Int>()

    /**
     * Дескрипторы, реально стоящие в цикле.
     *
     * Нужен отдельный набор: «список ждуших пуст» и «дескриптор снят с
     * учёта» — не одно и то же. Без него повторная регистрация давала бы
     * EEXIST от epoll: порт ещё в цикле, а ждущих уже нет.
     */
    private val registered = HashSet<Long>()

    /** Таблицы трогают два потока — нужна блокировка. */
    private val lock = Lock()

    private var closed = false

    private val thread: LoopThread = createLoopThread { runLoop() }

    /** Буферы результатов цикла: итерация крутится часто, аллокаций не надо. */
    private val readyHandles = LongArray(MAX_READY)
    private val readyEvents = IntArray(MAX_READY)

    /** Одиночное ожидание: какая готовность и кого возобновить. */
    private class Waiter(
        val continuation: CancellableContinuation<Unit>,
        val interest: Int,
    )

    init {
        thread.start()
    }

    // ------------------------------------------------------------ корутины

    /** Приостановиться до появления данных на чтении [port]. */
    suspend fun awaitReadable(port: SerialPort) {
        await(port.rawHandle, SerialEvents.IN)
    }

    /** Приостановиться, пока буфер линии принимает запись [port]. */
    suspend fun awaitWritable(port: SerialPort) {
        await(port.rawHandle, SerialEvents.OUT)
    }

    /**
     * Прочитать до [size] байт, ожидая готовности не дольше [timeoutMs].
     *
     * @param timeoutMs мс; < 0 — ждать без ограничения, 0 — не ждать.
     * @return число прочитанных байт, 0 — таймаут.
     */
    suspend fun readAtMost(
        port: SerialPort,
        dst: ByteArray,
        offset: Int = 0,
        size: Int = dst.size - offset,
        timeoutMs: Int,
    ): Int {
        if (!awaitWithTimeout(port.rawHandle, SerialEvents.IN, timeoutMs)) return 0
        return port.read(dst, offset, size)
    }

    /**
     * Записать [src] целиком, дожидаясь готовности линии.
     *
     * Бросает [pw.binom.serial.SerialException.SerialWriteTimeoutException],
     * если запись не влезла в таймаут порта: молча терять байты в потоковом
     * протоколе нельзя.
     */
    suspend fun writeSuspending(
        port: SerialPort,
        src: ByteArray,
        offset: Int = 0,
        size: Int = src.size - offset,
    ) {
        awaitWritable(port)
        port.write(src, offset, size)
    }

    /**
     * Поток чанков из [port]: каждый [chunkSize] байт — один эмисс.
     *
     * Чанки, а не байты по одному: аллокация на каждый байт убивает
     * пропускную способность.
     *
     * Поток завершается, когда порт закрыт или коллектор отменил сбор.
     */
    fun readFlow(port: SerialPort, chunkSize: Int = DEFAULT_CHUNK): Flow<ByteArray> = flow {
        require(chunkSize > 0) { "chunkSize must be positive" }
        val buffer = ByteArray(chunkSize)
        while (port.isOpen) {
            awaitReadable(port)
            val read = port.read(buffer, 0, chunkSize)
            if (read > 0) {
                emit(buffer.copyOf(read))
            }
            // read == 0 — таймаут чтения порта: данных не было, продолжаем
            // ждать. Порт закрыт — выходим по условию цикла.
        }
    }

    // --------------------------------------------------------------- цикл

    /**
     * Приостановиться до готовности [handle] к [interest].
     *
     * Регистрация и постановка ожидания — под одной блокировкой: иначе
     * поток-цикл успел бы разбудить дескриптор между «посчитал, что новый»
     * и «добавил в таблицу», и ожидание повисло бы навсегда.
     */
    private suspend fun await(handle: Long, interest: Int) {
        checkOpen()
        suspendCancellableCoroutine { continuation ->
            // Регистрация и постановка ожидания — под ОДНОЙ блокировкой:
            // иначе цикл успел бы отработать событие между ними, и ожидание
            // повисло бы навсегда.
            lock.with {
                waiters.getOrPut(handle) { ArrayList(2) } += Waiter(continuation, interest)
                ensureRegisteredLocked(handle, interest)
            }

            // Цикл мог заснуть до регистрации — будим, иначе готовность
            // потерялась бы до следующего события линии.
            selector.wakeup()

            continuation.invokeOnCancellation {
                lock.with {
                    val list = waiters[handle]
                    if (list != null) {
                        list.removeAll { it.continuation === continuation }
                        if (list.isEmpty()) waiters.remove(handle)
                    }
                    releaseIfIdleLocked(handle)
                }
            }
        }
    }

    /**
     * Ожидание с таймаутом. `true` — готова, `false` — таймаут.
     *
     * Таймаут живёт ЗДЕСЬ, а не в C-слое: ожидание с таймаутом не должно
     * мешать остальным портам того же цикла.
     */
    private suspend fun awaitWithTimeout(handle: Long, interest: Int, timeoutMs: Int): Boolean {
        if (timeoutMs < 0) {
            await(handle, interest)
            return true
        }
        if (timeoutMs == 0) {
            return pollOnce(handle, interest)
        }
        var ready = false
        withTimeoutOrNull(timeoutMs.toLong()) {
            await(handle, interest)
            ready = true
        }
        return ready
    }

    /** Однократный опрос без приостановки: `timeoutMs == 0`. */
    private fun pollOnce(handle: Long, interest: Int): Boolean {
        lock.with { ensureRegisteredLocked(handle, interest) }
        val count = selector.awaitInto(0, readyHandles, readyEvents)
        var ready = false
        for (index in 0 until count) {
            if (readyHandles[index] != handle) continue
            if (readyEvents[index] and interest != 0) {
                ready = true
                break
            }
        }
        if (!ready) lock.with { releaseIfIdleLocked(handle) }
        return ready
    }

    /**
     * Гарантировать, что дескриптор в цикле с интересом не меньше [interest].
     * Вызывается ПОД [lock].
     *
     * Интерес — СУММА всех ожиданий этого порта: читатель и писатель не
     * должны снимать интерес друг у друга.
     */
    private fun ensureRegisteredLocked(handle: Long, interest: Int) {
        val sum = (interestByHandle[handle] ?: 0) or interest
        interestByHandle[handle] = sum
        if (registered.add(handle)) {
            selector.register(handle, sum)
        } else {
            selector.update(handle, sum)
        }
    }

    /** Снять регистрацию, если по дескриптору больше никого не ждёт. Под [lock]. */
    private fun releaseIfIdleLocked(handle: Long) {
        val list = waiters[handle]
        val idle = list == null || list.isEmpty()
        if (idle && registered.remove(handle)) {
            interestByHandle.remove(handle)
            selector.unregister(handle)
        }
    }

    private fun runLoop() {
        while (true) {
            if (lock.with { closed }) break
            val count = selector.awaitInto(LOOP_POLL_MS, readyHandles, readyEvents)
            for (index in 0 until count) {
                dispatch(readyAt(readyHandles[index], readyEvents[index]))
            }
        }
    }

    /** Разбудить подходящих ожидающих по одному событию. */
    private fun dispatch(event: SerialReady) {
        val mask = (if (event.readable) SerialEvents.IN else 0) or
            (if (event.writable) SerialEvents.OUT else 0) or
            (if (event.error) SerialEvents.ERR else 0) or
            (if (event.hungUp) SerialEvents.HUP else 0)

        val targets = lock.with {
            val list = waiters[event.handle] ?: return@with emptyList()
            val matched = list.filter { it.interest and mask != 0 }
            if (matched.isNotEmpty()) {
                // Снимаем их ЗДЕСЬ: повторный resume продолжения — ошибка.
                list.removeAll(matched)
            }
            if (list.isEmpty()) {
                waiters.remove(event.handle)
                // Порт остался без ждущих — регистрация больше не нужна:
                // иначе закрытый порт продолжал бы будить цикл на HUP
                // навсегда. Снимаем ДО resume: иначе возобновлённая корутина
                // успела бы перерегистрироваться под уже-снятую регистрацию.
                releaseIfIdleLocked(event.handle)
            }
            matched
        }
        for (waiter in targets) {
            waiter.continuation.resume(Unit)
        }
    }

    override fun close() {
        val wasClosed = lock.with {
            if (closed) {
                false
            } else {
                closed = true
                true
            }
        }
        if (!wasClosed) return
        // Сначала флаг и будильник, потом join: поток спит в wait().
        selector.wakeup()
        thread.interrupt()
        thread.join(JOIN_TIMEOUT_MS)
        selector.close()
    }

    private fun checkOpen() {
        check(!lock.with { closed }) { "SerialEventLoop ('$name') закрыт" }
    }

    private companion object {
        /**
         * Период опроса цикла, мс.
         *
         * Цикл и так спит в `wait()` до события, а [close] будит его через
         * [SerialSelector.wakeup]; этот таймаут — страховка на случай
         * платформы, где будильник не дошёл.
         */
        const val LOOP_POLL_MS = 200

        const val JOIN_TIMEOUT_MS = 2_000L

        /** Сколько готовностей принимает один проход цикла. */
        const val MAX_READY = 64

        /** Размер чанка [readFlow] по умолчанию. */
        const val DEFAULT_CHUNK = 256
    }
}
