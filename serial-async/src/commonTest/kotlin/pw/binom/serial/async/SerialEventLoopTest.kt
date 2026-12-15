package pw.binom.serial.async

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import pw.binom.serial.SerialConfig
import pw.binom.serial.openSerialPort
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Интеграционные тесты событийного слоя через pty-пару.
 *
 * Пара поднимается снаружи (socat), как и в тестах serial-core:
 * ```
 * socat pty,raw,echo=0,link=/tmp/ttyA pty,raw,echo=0,link=/tmp/ttyB
 * ```
 * Без неё тесты пропускают себя сами — на CI socat поднимают перед прогоном.
 */
class SerialEventLoopTest {

    private val config = SerialConfig(readTimeoutMs = 3_000, writeTimeoutMs = 3_000)

    private fun portsOrNull(): Pair<pw.binom.serial.SerialPort, pw.binom.serial.SerialPort>? =
        try {
            openSerialPort(PORT_A, config) to openSerialPort(PORT_B, config)
        } catch (_: pw.binom.serial.SerialException.OpenException) {
            println("SKIP: $PORT_A + $PORT_B not available (start socat first)")
            null
        }

    @Test
    fun suspendingReadReturnsWrittenBytes() = runBlocking {
        val ports = portsOrNull() ?: return@runBlocking
        val (portA, portB) = ports
        SerialEventLoop("test").use { loop ->
            try {
                val payload = "PONG".encodeToByteArray()
                portA.write(payload)

                val buffer = ByteArray(payload.size)
                val read = loop.readAtMost(portB, buffer, timeoutMs = 3_000)
                assertEquals(payload.size, read, "ожидалось $payload.size байт через pty")
                assertContentEquals(payload, buffer)
            } finally {
                portA.close()
                portB.close()
            }
        }
    }

    @Test
    fun readFlowEmitsChunks() = runBlocking {
        val ports = portsOrNull() ?: return@runBlocking
        val (portA, portB) = ports
        SerialEventLoop("test").use { loop ->
            try {
                val payload = ByteArray(512) { (it * 31).toByte() }
                portA.write(payload)

                val chunks = loop.readFlow(portB, chunkSize = 64).take(8).toList()
                assertEquals(8, chunks.size, "ожидалось 8 чанков по 64 байта")
                val collected = chunks.fold(ByteArray(0)) { acc, chunk -> acc + chunk }
                assertEquals(payload.size, collected.size)
                assertContentEquals(payload, collected)
            } finally {
                portA.close()
                portB.close()
            }
        }
    }

    @Test
    fun selectorReportsReadinessForBothPorts() = runBlocking {
        val ports = portsOrNull() ?: return@runBlocking
        val (portA, portB) = ports
        SerialSelector().use { selector ->
            try {
                // OUT на pty готов всегда, а IN — только когда есть данные.
                // Поэтому интересы разные: иначе первый же await вернул бы
                // «готово к записи» и мы бы не проверили чтение.
                selector.register(portB.rawHandle, SerialEvents.IN)

                portA.write("PING".encodeToByteArray())

                val onB = selector.await(3_000).firstOrNull { it.handle == portB.rawHandle }
                assertNotNull(onB, "порт B должен появиться в готовностях")
                assertTrue(onB.readable, "ожидалась готовность к чтению: $onB")

                // OUT на pty готов сразу — отдельная регистрация и отдельный await.
                selector.register(portA.rawHandle, SerialEvents.OUT)
                val onA = selector.await(3_000).firstOrNull { it.handle == portA.rawHandle }
                assertNotNull(onA, "порт A должен появиться в готовностях")
                assertTrue(onA.writable, "ожидалась готовность к записи: $onA")

                selector.unregister(portB.rawHandle)
                selector.unregister(portA.rawHandle)
            } finally {
                portA.close()
                portB.close()
            }
        }
    }

    private companion object {
        const val PORT_A = "/tmp/ttyA"
        const val PORT_B = "/tmp/ttyB"
    }
}
