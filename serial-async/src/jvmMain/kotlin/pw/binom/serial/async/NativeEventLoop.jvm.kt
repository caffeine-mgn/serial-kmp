package pw.binom.serial.async

import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * JVM-цикл готовности: тот же `serial_event.c`, но вызовы через FFM.
 *
 * ## Дубликат загрузчика
 *
 * Распаковка библиотеки из jar повторяет [pw.binom.serial.ffm.SerialCore] —
 * намеренно: загрузчик там internal, а тащить его наружу ради двух строк
 * значило бы расширять публичный API serial-core. Библиотеки разные
 * (libserialcore / libserialevent), поэтому и загрузчики раздельные.
 */
internal class JvmNativeEventLoop : NativeEventLoop {

    private val arena: Arena = Arena.ofShared()

    private var loop: MemorySegment = LIB.create()

    override fun add(handle: Long, events: Int) {
        val result = LIB.add.invokeExact(loop, handle, events) as Int
        check(result >= 0) { "serial_event_loop_add(handle=$handle): $result" }
    }

    override fun update(handle: Long, events: Int) {
        val result = LIB.update.invokeExact(loop, handle, events) as Int
        check(result >= 0) { "serial_event_loop_update(handle=$handle): $result" }
    }

    override fun remove(handle: Long) {
        // Результат обязателен: invokeExact сравнивает тип call-site с типом
        // хэндла, и выброшенное значение дало бы там void вместо int.
        val result = LIB.remove.invokeExact(loop, handle) as Int
        check(result >= 0) { "serial_event_loop_remove(handle=$handle): $result" }
    }

    override fun wait(timeoutMs: Int, handles: LongArray, events: IntArray): Int {
        val handleSegment = arena.allocate(handles.size.toLong() * LONG_SIZE)
        val eventSegment = arena.allocate(events.size.toLong() * INT_SIZE)
        val count = LIB.wait.invokeExact(loop, timeoutMs, handleSegment, eventSegment, handles.size) as Int
        if (count > 0) {
            handleSegment.toArray(ValueLayout.JAVA_LONG).copyInto(handles, 0, 0, count)
            eventSegment.toArray(ValueLayout.JAVA_INT).copyInto(events, 0, 0, count)
        }
        return count
    }

    override fun wakeup() {
        LIB.wakeup.invokeExact(loop)
    }

    override fun close() {
        LIB.destroy.invokeExact(loop)
        arena.close()
    }

    private companion object {
        const val LONG_SIZE = 8L
        const val INT_SIZE = 4L

        /** Символы `serial_event.h`, связанные через FFM. */
        object LIB {
            private val linker: Linker = Linker.nativeLinker()

            private val lookup: SymbolLookup = SymbolLookup.libraryLookup(
                SerialEventLibrary.extract().toPath(),
                Arena.ofShared(),
            )

            private fun downcall(name: String, descriptor: FunctionDescriptor): MethodHandle =
                linker.downcallHandle(
                    lookup.find(name).orElseThrow {
                        IllegalStateException("Символ '$name' не найден в libserialevent")
                    },
                    descriptor,
                )

            val create: MethodHandle = downcall(
                "serial_event_loop_create",
                FunctionDescriptor.of(ValueLayout.ADDRESS),
            )
            val destroy: MethodHandle = downcall(
                "serial_event_loop_destroy",
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS),
            )
            val add: MethodHandle = downcall(
                "serial_event_loop_add",
                FunctionDescriptor
                    .of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT),
            )
            val update: MethodHandle = downcall(
                "serial_event_loop_update",
                FunctionDescriptor
                    .of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT),
            )
            val remove: MethodHandle = downcall(
                "serial_event_loop_remove",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG),
            )
            val wait: MethodHandle = downcall(
                "serial_event_loop_wait",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                ),
            )
            val wakeup: MethodHandle = downcall(
                "serial_event_loop_wakeup",
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS),
            )

            /** Возвращает адрес цикла; вызывающий оборачивает его в MemorySegment. */
            fun create(): MemorySegment {
                val pointer = create.invokeExact() as MemorySegment
                return pointer
            }
        }
    }
}

/** Распаковка `libserialevent` из jar во временный каталог. */
internal object SerialEventLibrary {

    private const val LIBRARY_NAME = "serialevent"

    fun extract(): File {
        val resourcePath = resourcePath()
        val stream = SerialEventLibrary::class.java.getResourceAsStream(resourcePath)
            ?: error(
                "Нативная библиотека не найдена в jar: $resourcePath. " +
                    "Поддерживаемые платформы: linux-x64, linux-arm64, windows-x64, macos-arm64.",
            )

        val extension = when {
            isWindows() -> ".dll"
            isMac() -> ".dylib"
            else -> ".so"
        }
        val tempDir = Files.createTempDirectory(LIBRARY_NAME).toFile()
        tempDir.deleteOnExit()
        val target = File(tempDir, "lib$LIBRARY_NAME$extension")
        target.deleteOnExit()

        stream.use { input ->
            Files.copy(input, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return target
    }

    private fun resourcePath(): String {
        val os = when {
            isWindows() -> "windows"
            isMac() -> "macos"
            else -> "linux"
        }
        val arch = when (System.getProperty("os.arch").lowercase()) {
            "aarch64", "arm64" -> "arm64"
            else -> "x64"
        }
        val extension = when (os) {
            "windows" -> "dll"
            "macos" -> "dylib"
            else -> "so"
        }
        return "/native/$os-$arch/lib$LIBRARY_NAME.$extension"
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")

    private fun isMac(): Boolean =
        System.getProperty("os.name").lowercase().let { it.contains("mac") || it.contains("darwin") }
}

/** Платформенная фабрика цикла готовности. */
internal actual fun createNativeEventLoop(): NativeEventLoop = JvmNativeEventLoop()
