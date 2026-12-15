package pw.binom.serial.async

/**
 * Флаги готовности порта. Совпадают с `SERIAL_EV_*` из `serial_event.h`.
 *
 * Отдельный тип-объект, а не набор boolean: флаг — это одно значение, его
 * удобно суммировать (несколько ожиданий одного порта) и сравнивать.
 */
object SerialEvents {

    /** Есть данные на чтение. */
    const val IN: Int = 1

    /** Буфер линии принимает запись. */
    const val OUT: Int = 2

    /** Ошибка линии: переполнение, framing и т.п. */
    const val ERR: Int = 4

    /** Линия оборвалась либо порт закрыт. */
    const val HUP: Int = 8
}

/**
 * Что произошло с портом по итогам ожидания.
 *
 * `readable`/`writable` — готовность; `error`/`hungUp` — состояние линии.
 * Отличить «пир закрыл порт» от «порт сломан» на уровне ядра нельзя, и
 * делать вид, что можно, не надо — поэтому [hungUp] без объяснений.
 */
data class SerialReady(
    val handle: Long,
    val readable: Boolean = false,
    val writable: Boolean = false,
    val error: Boolean = false,
    val hungUp: Boolean = false,
) {
    override fun toString(): String = buildString {
        append("SerialReady(handle=").append(handle)
        if (readable) append(" read")
        if (writable) append(" write")
        if (error) append(" error")
        if (hungUp) append(" hungUp")
        append(')')
    }
}
