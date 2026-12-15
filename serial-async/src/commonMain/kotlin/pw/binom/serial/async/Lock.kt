package pw.binom.serial.async

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Кроссплатформенная блокировка для таблиц событийного цикла.
 *
 * ## Зачем
 *
 * Таблицу ожидающих корутин трогают два потока: поток-цикл (разбуживает
 * готовность) и корутины (ставят и снимают порты на учёте). `@Volatile` и
 * `synchronized` есть только на JVM; `kotlinx.atomicfu` даёт и то, и другое
 * на обеих платформах без самописных спинлоков.
 *
 * ## Почему не kotlinx.coroutines.sync.Mutex
 *
 * `Mutex` — suspend-примитив: цикл не корутина, он блокируется в `wait()` и
 * не может звать suspend-функции. Нужен обычный блокирующий мьютекс.
 */
internal class Lock {
    private val obj = SynchronizedObject()

    inline fun <T> with(block: () -> T): T = synchronized(obj, block)

    // Небольшой хак: `synchronized` из atomicfu — inline-функция с receiver,
    // поэтому внутри inline-метода её надо звать напрямую.
    private companion object
}
