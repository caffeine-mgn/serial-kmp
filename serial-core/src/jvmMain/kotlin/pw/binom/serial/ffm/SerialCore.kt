package pw.binom.serial.ffm

import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Мост к `serial_core.c` через FFM (`java.lang.foreign`).
 *
 * ## Почему FFM, а не JNI
 *
 * JNI-обёртка держала `jni.h`/`jni_md.h` и обязывала провижинить чужие
 * заголовки при кросс-сборке linux/mingw-библиотеки на macOS. FFM не требует
 * ни одного JNI-заголовка: нативная библиотека — чистый C, сигнатуры описаны
 * здесь же. Плюс вызов идёт без JNI-перехода, что заметно на блокирующих
 * вызовах с таймаутом.
 *
 * Цена: потребителю JVM нужен JDK 22+ (`java.lang.foreign` финален там).
 * Байткод при этом остаётся 17.
 *
 * ## Про буферы
 *
 * В аргумент `ADDRESS` downcall **heap-сегмент не годится** (JDK отказывает:
 * «Heap segment not allowed»), поэтому массивы копируются в нативный сегмент
 * confined-арены и обратно. Копия на вызов — для COM-порта это ничто на
 * фоне системного вызова с таймаутом.
 *
 * ## Соглашение
 *
 * Методы возвращают `Int`/`Long`; отрицательное значение — код ошибки
 * `SERIAL_ERR_*` из `serial_core.h`, ноль и положительные — результат.
 * Handle непрозрачен: на POSIX это `fd`, на Windows — `HANDLE` в `intptr_t`.
 */
internal object SerialCore {

    /** Код ошибки: порт не открылся. */
    const val ERR_OPEN = -1
    const val ERR_IOCTL = -2
    const val ERR_BAUD = -3
    const val ERR_IO = -4
    const val ERR_TIMEOUT = -5
    const val ERR_CLOSED = -6
    const val ERR_ARG = -7

    private const val LIBRARY_NAME = "serialcore"

    /** `struct serial_config_t`: 7 × int. Порядок полей = порядок в C. */
    private const val CONFIG_SIZE = 28

    /** Общий размер буфера энумерации портов. */
    private const val LIST_CAPACITY = 64 * 256

    /**
     * Максимальная длина строки ошибки в [errorText]: C-возвращает статические
     * литералы (самый длинный ~20 байт), запас на будущее. Вьюха, не копия.
     */
    private const val ERROR_TEXT_MAX = 256L

    private val linker: Linker = Linker.nativeLinker()

    private var lookup: SymbolLookup? = null

    private val intFn = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)

    private val openFn by lazy {
        downcall(
            "serial_open",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }
    private val readFn by lazy {
        downcall(
            "serial_read",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
            ),
        )
    }
    private val writeFn by lazy {
        downcall(
            "serial_write",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
            ),
        )
    }
    private val flushFn by lazy { downcall("serial_flush", intFn) }
    private val drainFn by lazy { downcall("serial_drain", intFn) }
    private val closeFn by lazy { downcall("serial_close", intFn) }
    private val listFn by lazy {
        downcall(
            "serial_list",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
        )
    }
    private val errorTextFn by lazy {
        downcall("serial_error_text", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    }

    /** Загружает нативную библиотеку. Идемпотентно. */
    fun ensureLoaded() {
        if (lookup != null) return
        synchronized(this) {
            if (lookup != null) return
            val path = extractLibrary().toPath()
            lookup = SymbolLookup.libraryLookup(path, Arena.ofShared())
        }
    }

    private fun downcall(name: String, descriptor: FunctionDescriptor): MethodHandle {
        ensureLoaded()
        val symbol = lookup!!
            .find(name)
            .orElseThrow { IllegalStateException("Символ '$name' не найден в lib$LIBRARY_NAME") }
        return linker.downcallHandle(symbol, descriptor)
    }

    // ----------------------------------------------------------------- API

    /** Открыть порт. Возвращает handle либо отрицательный код ошибки. */
    fun open(
        path: String,
        baudRate: Int,
        dataBits: Int,
        parity: Int,
        stopBits: Int,
        flowControl: Int,
        readTimeoutMs: Int,
        writeTimeoutMs: Int,
    ): Long = withArena { arena ->
        val config = arena.allocate(CONFIG_SIZE.toLong())
        config.set(ValueLayout.JAVA_INT, 0L, baudRate)
        config.set(ValueLayout.JAVA_INT, 4L, dataBits)
        config.set(ValueLayout.JAVA_INT, 8L, parity)
        config.set(ValueLayout.JAVA_INT, 12L, stopBits)
        config.set(ValueLayout.JAVA_INT, 16L, flowControl)
        config.set(ValueLayout.JAVA_INT, 20L, readTimeoutMs)
        config.set(ValueLayout.JAVA_INT, 24L, writeTimeoutMs)

        val pathSegment = arena.allocateFrom(path, StandardCharsets.UTF_8)
        openFn.invokeExact(pathSegment, config) as Long
    }

    /** Прочитать до [length] байт. 0 — таймаут, <0 — ошибка. */
    fun read(handle: Long, buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (length <= 0) return 0
        return withArena { arena ->
            val scratch = arena.allocate(length.toLong())
            val result = readFn.invokeExact(handle, scratch, length, timeoutMs) as Int
            if (result > 0) {
                MemorySegment.copy(scratch, ValueLayout.JAVA_BYTE, 0L, buffer, offset, result)
            }
            result
        }
    }

    /** Записать [length] байт. Возвращает число записанных, <0 — ошибка. */
    fun write(handle: Long, buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (length <= 0) return 0
        return withArena { arena ->
            val scratch = arena.allocate(length.toLong())
            MemorySegment.copy(buffer, offset, scratch, ValueLayout.JAVA_BYTE, 0L, length)
            writeFn.invokeExact(handle, scratch, length, timeoutMs) as Int
        }
    }

    fun flush(handle: Long): Int = flushFn.invokeExact(handle) as Int

    fun drain(handle: Long): Int = drainFn.invokeExact(handle) as Int

    fun close(handle: Long): Int = closeFn.invokeExact(handle) as Int

    /** Список путей: последовательность C-строк с завершающим `\0`. */
    fun list(): Array<String> = withArena { arena ->
        val buffer = arena.allocate(LIST_CAPACITY.toLong())
        val total = listFn.invokeExact(buffer, LIST_CAPACITY) as Int
        if (total <= 0) {
            emptyArray()
        } else {
            val bytes = ByteArray(total)
            MemorySegment.copy(buffer, ValueLayout.JAVA_BYTE, 0L, bytes, 0, total)
            bytes
                .decodeToString()
                .split('\u0000')
                .filter { it.isNotEmpty() }
                .toTypedArray()
        }
    }

    fun errorText(code: Int): String {
        val pointer = errorTextFn.invokeExact(code) as MemorySegment
        if (pointer.address() == 0L) return "unknown error"
        /*
         * Downcall вернул ADDRESS-сегмент с byteSize = 0:getString(0, …)
         * сканирует только границы сегмента и упал бы с «No null terminator
         * found». reinterpreter даёт вьюху нужной длины — сам C-буфер
         * (статические литералы serial_error_text) не копируется.
         */
        return pointer.reinterpret(ERROR_TEXT_MAX).getString(0, StandardCharsets.UTF_8)
    }

    // -------------------------------------------------------------- утилиты

    /**
     * Конфайн-арена на один вызов.
     *
     * Арена закрывается сразу после блока: нативные сегменты должны умирать
     * вместе с вызовом, иначе shared-арена росла бы навсегда.
     */
    private inline fun <T> withArena(block: (Arena) -> T): T {
        val arena = Arena.ofConfined()
        try {
            return block(arena)
        } finally {
            arena.close()
        }
    }

    /**
     * Распаковывает библиотеку из jar во временный каталог.
     *
     * Именно распаковка, а не `System.loadLibrary`: внутри jar библиотека
     * невидима линкеру.
     */
    private fun extractLibrary(): File {
        val resourcePath = resourcePath()
        val stream = SerialCore::class.java.getResourceAsStream(resourcePath)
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
