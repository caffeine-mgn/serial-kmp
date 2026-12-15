@file:OptIn(ExperimentalForeignApi::class)

package pw.binom.serial.async

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import pw.binom.serial.event.c.serial_event_loop_add
import pw.binom.serial.event.c.serial_event_loop_create
import pw.binom.serial.event.c.serial_event_loop_destroy
import pw.binom.serial.event.c.serial_event_loop_remove
import pw.binom.serial.event.c.serial_event_loop_t
import pw.binom.serial.event.c.serial_event_loop_update
import pw.binom.serial.event.c.serial_event_loop_wait
import pw.binom.serial.event.c.serial_event_loop_wakeup

/**
 * Нативный цикл готовности: прямые вызовы cinterop к `serial_event.c`.
 *
 * Тот же C, что и на JVM (там — через FFM), поэтому семантика идентична:
 * epoll на Linux, kqueue на macOS, WaitCommEvent на Windows.
 */
internal class CNativeEventLoop : NativeEventLoop {

    private val loop: CPointer<serial_event_loop_t> =
        serial_event_loop_create() ?: error("serial_event_loop_create: не хватило ресурсов")

    override fun add(handle: Long, events: Int) {
        val result = serial_event_loop_add(loop, handle, events)
        check(result >= 0) { "serial_event_loop_add(handle=$handle): $result" }
    }

    override fun update(handle: Long, events: Int) {
        val result = serial_event_loop_update(loop, handle, events)
        check(result >= 0) { "serial_event_loop_update(handle=$handle): $result" }
    }

    override fun remove(handle: Long) {
        serial_event_loop_remove(loop, handle)
    }

    override fun wait(timeoutMs: Int, handles: LongArray, events: IntArray): Int = memScoped {
        // C заполняет массивы по адресам: выделяем их на вызов и копируем
        // наружу. memScoped освободит их по выходе из блока.
        val handleSegment = allocArray<LongVar>(handles.size)
        val eventSegment = allocArray<IntVar>(events.size)
        val count = serial_event_loop_wait(loop, timeoutMs, handleSegment, eventSegment, handles.size)
        if (count > 0) {
            for (index in 0 until count) {
                handles[index] = handleSegment[index]
                events[index] = eventSegment[index]
            }
        }
        count
    }

    override fun wakeup() {
        serial_event_loop_wakeup(loop)
    }

    override fun close() {
        serial_event_loop_destroy(loop)
    }
}

/** Платформенная фабрика цикла готовности. */
internal actual fun createNativeEventLoop(): NativeEventLoop = CNativeEventLoop()
