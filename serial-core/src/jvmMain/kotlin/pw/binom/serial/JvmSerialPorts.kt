package pw.binom.serial

import pw.binom.serial.ffm.SerialCore

/** Перечислить доступные порты. Не бросает: при сбое энумерации — пустой список. */
actual fun listSerialPorts(): List<SerialPortInfo> =
    runCatching {
        SerialCore.ensureLoaded()
        SerialCore.list().map { path ->
            SerialPortInfo(
                name = path.substringAfterLast('/'),
                description = null,
                path = path,
            )
        }
    }.getOrElse {
        emptyList()
    }

/** Открыть порт по имени/пути из [listSerialPorts] или вручную. */
actual fun openSerialPort(name: String, config: SerialConfig): SerialPort {
    SerialCore.ensureLoaded()
    val handle = SerialCore.open(
        path = name,
        baudRate = config.baudRate,
        dataBits = config.dataBits,
        parity = config.parity.code(),
        stopBits = config.stopBits.code(),
        flowControl = config.flowControl.code(),
        readTimeoutMs = config.readTimeoutMs,
        writeTimeoutMs = config.writeTimeoutMs,
    )
    if (handle < 0) {
        val text = SerialCore.errorText(handle.toInt())
        if (handle.toInt() == SerialCore.ERR_BAUD || handle.toInt() == SerialCore.ERR_ARG) {
            throw SerialException.UnsupportedConfigException("open '$name': $text")
        }
        throw SerialException.OpenException(name, "open '$name' failed: $text")
    }
    return JvmSerialPort(
        handle = handle,
        serialInfo = SerialPortInfo(name = name.substringAfterLast('/'), description = null, path = name),
        config = config,
    )
}
