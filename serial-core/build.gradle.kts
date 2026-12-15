/*
 * serial-core — блокирующий доступ к COM-порту.
 *
 * Правила и решения — в ../ARCHITECTURE.md. Кратко:
 *   - нативные таргеты: то же C-ядро `serial_core.c` в статическом архиве
 *     + cinterop; потребителю компилятор C не нужен;
 *   - JVM: ТОТ ЖЕ C-файл в динамической библиотеке, вызовы через FFM
 *     (java.lang.foreign). JNI-моста нет намеренно: он держал jni_md.h и
 *     обязывал провижинить чужие заголовки при кросс-сборке на macOS.
 */
import org.gradle.plugins.signing.SigningExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.konan.target.Family
import org.jetbrains.kotlin.konan.target.HostManager
import org.jetbrains.kotlin.konan.target.KonanTarget
import pw.binom.kotlin.clang.addStatic
import pw.binom.kotlin.clang.clangBuildDynamic
import pw.binom.kotlin.clang.clangBuildStatic
import pw.binom.kotlin.clang.compileTaskName
import pw.binom.kotlin.clang.eachNative
import java.io.File
import java.util.Base64

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kn.clang)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
    alias(libs.plugins.vanniktech.maven.publish)
}

val KOTLIN_VERSION = "2.5.0"

val NATIVE_DIR = file("src/nativeCore")
val NATIVE_CORE_SRC = file("$NATIVE_DIR/serial_core.c")
val NATIVE_CORE_HEADER = file("$NATIVE_DIR/serial_core.h")

/** Каталог, куда складываются собранные JVM-библиотеки перед упаковкой в jar. */
val JVM_NATIVE_DIR = layout.buildDirectory.dir("jvmNative")

// ---------- Пишем cinterop .def с абсолютными путями ----------

val cinteropDefProvider = layout.buildDirectory.file("cinterop/serial_core.def")

/*
 * `defFile` у cinterop — не ленивое свойство, а обычный `File`, поэтому
 * значение здесь материализуется. Provider остаётся для задачи генерации:
 * она объявляет выход лениво и переживает configuration cache.
 */
val cinteropDefFile: File = cinteropDefProvider.get().asFile

val generateCinteropDef = tasks.register<GenerateCinteropDef>("generateCinteropDef") {
    header.set(NATIVE_CORE_HEADER)
    includeDir.set(NATIVE_DIR)
    packageName.set("pw.binom.serial.core")
    defFile.set(cinteropDefProvider)
}

kotlin {
    /*
     * 🔴 Два разных числа: TOOLCHAIN 25 — каким компилятором собираем (FFM
     * финален с JDK 22), jvmTarget 17 — какой байткод отдаём.
     */
    jvmToolchain(25)

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    linuxX64()
    linuxArm64()
    mingwX64()
    macosArm64()

    applyDefaultHierarchyTemplate()

    sourceSets {
        val commonMain = getByName("commonMain") {
            dependencies {
                api(kotlin("stdlib"))
            }
        }
        val commonTest = getByName("commonTest") {
            dependencies {
                implementation(kotlin("test"))
            }
        }
        val jvmTest = getByName("jvmTest") {
            dependencies {
                implementation(libs.junit.jupiter)
            }
        }
    }

    /*
     * Натив: C-ядро компилируется в статический архив и линкуется в каждый klib.
     * Потребителю не нужен ни компилятор C, ни установленный NDK — только klib.
     */
    eachNative {
        val staticTask = clangBuildStatic(target = konanTarget, name = "serialcore") {
            konanVersion.set(KOTLIN_VERSION)
            compileArgs("-std=gnu11", "-Wall")
            include(NATIVE_DIR)
            compileFile(NATIVE_CORE_SRC)
            optimizationLevel(2)
        }
        staticTask.dependsOn(generateCinteropDef)
        staticTask.dependsOn(tasks.named("downloadKotlinNativeDistribution"))
        tasks
            .matching { it.name.startsWith("cinteropSerial_core") }
            .configureEach { dependsOn(generateCinteropDef) }
        tasks.findByName(compileTaskName)?.let { compileTask ->
            compileTask.dependsOn(staticTask)
            /*
             * addStatic кладёт архив в freeCompilerArgs строкой
             * (`-include-binary <путь>`) — Gradle видит ту же строку и
             * считает задачу UP-TO-DATE, хотя архив пересобран. А klib
             * встраивает архив внутрь себя (included/libserialcore.a),
             * т.е. его содержимое зависит от .a. Объявляем .a входом
             * задачи по содержимому — иначе build cache вернёт старый
             * klib со старым C-кодом (ловили на CI: macosArm64-тесты
             * гоняли артефакт до kqueue-фикса).
             */
            compileTask.inputs.file(staticTask.staticFile)
        }

        binaries {
            compilations["main"].apply {
                addStatic(staticTask.staticFile)
                cinterops {
                    create("serial_core") {
                        defFile = cinteropDefFile
                        includeDirs(NATIVE_DIR.absolutePath)
                    }
                }
            }
        }
    }

    /*
     * JVM: ТОТ ЖЕ serial_core.c в динамической библиотеке. Никакого JNI —
     * Kotlin зовёт символы через java.lang.foreign (FFM), поэтому ни
     * jni.h, ни jni_md.h не нужны, и кросс-сборка на macOS не требует
     * провижиненных чужих заголовков.
     */
    val currentHost: KonanTarget = runCatching { HostManager.host }.getOrElse {
        // HostManager.host бросает IllegalStateException на Linux/aarch64:
        // K/N не поддерживает эту платформу как ХОСТ (только как target).
        val osName = System.getProperty("os.name").lowercase()
        val isArm = System.getProperty("os.arch").lowercase().let { it == "aarch64" || it == "arm64" }
        when {
            osName.contains("mac") -> KonanTarget.MACOS_ARM64
            osName.contains("win") -> KonanTarget.MINGW_X64
            isArm -> KonanTarget.LINUX_ARM64
            else -> KonanTarget.LINUX_X64
        }
    }

    val isMacHost = currentHost.family == Family.OSX
    val isLinuxArmHost = currentHost == KonanTarget.LINUX_ARM64
    val isWindowsHost = currentHost.family == Family.MINGW

    /*
     * Хост-windows — особый случай: кросс-линковка linux .so с него ломается —
     * lld из konan-llvm-windows не собран с поддержкой zlib и спотыкается о
     * zlib-сжатые .debug_*-секции crt-объектов linux-sysroot. На windows-джобе
     * jar нужен только для тестов (загрузчик выбирает либу по os.name —
     * windows-x64), поэтому собираем там ТОЛЬКО свой таргет; полный jar
     * (все ОС) собирается на macOS в release.yml.
     */
    val jvmHostTargets = buildList {
        if (isWindowsHost) {
            add(KonanTarget.MINGW_X64)
        } else {
            add(KonanTarget.LINUX_X64)
            add(KonanTarget.LINUX_ARM64)
            if (!isLinuxArmHost) add(KonanTarget.MINGW_X64)
            if (isMacHost) add(KonanTarget.MACOS_ARM64)
        }
    }

    val jvmBuildTasks = jvmHostTargets.associateWith { target ->
        clangBuildDynamic(target = target, name = "serialcore") {
            konanVersion.set(KOTLIN_VERSION)
            compileArgs("-std=gnu11", "-fPIC")
            include(NATIVE_DIR)
            compileFile(NATIVE_CORE_SRC)
            linkArgs("-lm")
            optimizationLevel(2)
        }.also { task ->
            task.dependsOn(tasks.named("downloadKotlinNativeDistribution"))
        }
    }

    val jvmCopyTasks = jvmBuildTasks.mapValues { (target, buildTask) ->
        val extension = when (target.family) {
            Family.MINGW -> "dll"
            Family.OSX -> "dylib"
            else -> "so"
        }
        val osDirectory = when (target.family) {
            Family.MINGW -> "windows"
            Family.OSX -> "macos"
            else -> "linux"
        }
        val archDirectory = when (target) {
            KonanTarget.LINUX_ARM64, KonanTarget.MACOS_ARM64 -> "arm64"
            else -> "x64"
        }
        tasks.register<Copy>("copySerialCore${target.name}") {
            from(buildTask.dynamicFile)
            rename { "libserialcore.$extension" }
            into(JVM_NATIVE_DIR.get().dir("$osDirectory-$archDirectory"))
        }
    }

    tasks.named("jvmProcessResources", Copy::class.java).configure {
        dependsOn(jvmCopyTasks.values)
        from(JVM_NATIVE_DIR) {
            include("**/libserialcore.*")
            into("native")
        }
    }
}

/*
 * Подпись включается только когда есть чем подписывать: CI передаёт
 * `-PsigningUseGpg=true` (+ импортированный ключ), локально можно передать
 * in-memory ключ через `-PsigningInMemoryKey*`. Без ключа `publishToMavenLocal`
 * работает как обычно (в Maven Central такой деплой всё равно не пройдёт
 * валидацию).
 */
val signingEnabled = findProperty("signingUseGpg") == "true" ||
    findProperty("signingInMemoryKey") != null ||
    findProperty("binom.gpg.private_key") != null

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    if (signingEnabled) {
        signAllPublications()
    }

    coordinates(
        groupId = "pw.binom",
        artifactId = "serial-core",
        version = project.version.toString(),
    )

    pom {
        name.set("serial-core")
        description.set(
            "Blocking serial port (COM / tty) access for Kotlin Multiplatform: one C core for " +
                "JVM (FFM), Linux, Windows and macOS",
        )
        url.set("https://github.com/caffeine-mgn/serial-kmp")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("subochev")
                name.set("Anton Subochev")
                email.set("caffeine.mgn@gmail.com")
            }
        }
        scm {
            connection.set("scm:git:git://github.com/caffeine-mgn/serial-kmp.git")
            developerConnection.set("scm:git:ssh://git@github.com/caffeine-mgn/serial-kmp.git")
            url.set("https://github.com/caffeine-mgn/serial-kmp")
        }
    }
}

/*
 * Подпись артефактов.
 *
 * `signingUseGpg=true` — режим CI: приватный ключ импортирован в системный
 * keyring, подпись идёт через бинарь `gpg` (useGpgCmd), имя ключа и пароль
 * приходят в `-Psigning.gnupg.keyName/passphrase`.
 *
 * По умолчанию — локальный режим: ключ читается из Gradle-свойств
 * (`signingInMemoryKey*` или `binom.gpg.*`), системный keyring не трогаем.
 */
pluginManager.withPlugin("signing") {
    if (findProperty("signingUseGpg") == "true") {
        extensions.configure<SigningExtension>("signing") {
            useGpgCmd()
        }
        logger.lifecycle(
            "[signing] Using system gpg via signing.gnupg.keyName=${findProperty("signing.gnupg.keyName")}",
        )
        return@withPlugin
    }

    val key = providers.gradleProperty("signingInMemoryKey").orNull
        ?: providers.gradleProperty("binom.gpg.private_key").orNull
    val keyId = providers.gradleProperty("signingInMemoryKeyId").orNull
        ?: providers.gradleProperty("binom.gpg.key_id").orNull
    val password = providers.gradleProperty("signingInMemoryKeyPassword").orNull
        ?: providers.gradleProperty("binom.gpg.password").orNull
    val isBase64 = providers.gradleProperty("signingInMemoryKeyIsBase64").orNull?.toBoolean() ?: false

    if (key != null && keyId != null && password != null) {
        val decodedKey = if (isBase64) {
            String(Base64.getDecoder().decode(key))
        } else {
            key.replace("\\n", "\n")
        }
        extensions.configure<SigningExtension>("signing") {
            useInMemoryPgpKeys(keyId, decodedKey, password)
        }
        logger.lifecycle("[signing] Using in-memory PGP key $keyId")
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(files(rootProject.file("config/detekt/detekt.yml")))
}
