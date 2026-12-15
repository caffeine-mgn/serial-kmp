import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Генерирует cinterop `.def` с абсолютными путями.
 *
 * ## Почему отдельный тип задачи
 *
 * `doLast { ... }` в build-скрипте — замыкание скрипта, и configuration cache
 * его не сериализует. Свойства задачи сериализуются, поэтому заголовок,
 * каталог и имя пакета объявлены как `@InputFile`/`@Internal`/`@Input`, а тело
 * — как `@TaskAction`.
 *
 * ## Почему пути абсолютные
 *
 * cinterop резолвится из каталога `.gradle` конкретного таргета; относительные
 * пути в `.def` там не разрешаются.
 */
abstract class GenerateCinteropDef : DefaultTask() {

    /** Заголовок, из которого строится `headers`/`headerFilter`. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    abstract val header: RegularFileProperty

    /** Каталог заголовков — уходит в `compilerOpts = -I...`. */
    @get:Internal
    abstract val includeDir: DirectoryProperty

    /** Пакет cinterop-обвязки Kotlin. */
    @get:Input
    abstract val packageName: Property<String>

    /** Куда пишется `.def`. */
    @get:OutputFile
    abstract val defFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val headerFile: File = header.get().asFile
        val includeFile: File = includeDir.get().asFile
        val target: File = defFile.get().asFile

        /*
         * Разделители — ТОЛЬКО прямые. Парсер .def ест обратный слэш как
         * escape-символ: на Windows `D:\a\serial-kmp` превращался в
         * `D:aserial-kmp` и clang падал с «file not found».
         */
        fun File.winPath(): String = absolutePath.replace('\\', '/')

        target.parentFile.mkdirs()
        target.writeText(
            buildString {
                appendLine("headers = ${headerFile.winPath()}")
                appendLine("headerFilter = ${headerFile.winPath()}")
                appendLine("package = ${packageName.get()}")
                appendLine("compilerOpts = -I${includeFile.winPath()}")
            },
        )
    }
}
