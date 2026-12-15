/*
 * serial-async — событийный слой и корутины поверх serial-core.
 *
 * Правила и решения — в ../ARCHITECTURE.md. Кратко:
 *   - C-ядро `serial_event.c`: epoll (Linux), kqueue (macOS),
 *     WaitCommEvent + WaitForMultipleObjects (Windows);
 *   - нативные таргеты: статический архив + cinterop;
 *   - JVM: та же C-библиотека + FFM (java.lang.foreign), без JNI.
 *
 * Зависимость от `pw.binom.net` сознательно НЕ берём: её селектор на Windows —
 * wepoll (IOCP + AFD) для сокетов, а comm-handle туда не встанет.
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
val EVENT_SRC = file("$NATIVE_DIR/serial_event.c")
val EVENT_HEADER = file("$NATIVE_DIR/serial_event.h")

val JVM_NATIVE_DIR = layout.buildDirectory.dir("jvmNative")

// ---------- Пишем cinterop .def с абсолютными путями ----------

val cinteropDefProvider = layout.buildDirectory.file("cinterop/serial_event.def")

/*
 * `defFile` у cinterop — не ленивое свойство, а обычный `File`, поэтому
 * значение здесь материализуется. Provider остаётся для задачи генерации:
 * она объявляет выход лениво и переживает configuration cache.
 */
val cinteropDefFile: File = cinteropDefProvider.get().asFile

val generateCinteropDef = tasks.register<GenerateCinteropDef>("generateCinteropDef") {
    header.set(EVENT_HEADER)
    includeDir.set(NATIVE_DIR)
    packageName.set("pw.binom.serial.event.c")
    defFile.set(cinteropDefProvider)
}

kotlin {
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
                api(project(":serial-core"))
                api(libs.coroutines.core)
                // Блокировка для таблиц ожидающих: на JVM это synchronized,
                // на нативе — свой мьютекс. Своих спинлоков не пишем.
                api(libs.atomicfu)
            }
        }
        val commonTest = getByName("commonTest") {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.coroutines.test)
            }
        }
        val jvmTest = getByName("jvmTest") {
            dependencies {
                implementation(libs.junit.jupiter)
            }
        }

        /*
         * Общий posix-слой.
         *
         * Дефолтный шаблон иерархии такого набора не даёт: у него есть
         * linuxMain/macosMain/appleMain, но нет общего предка для
         * «pthread-всех-кроме-Windows». А [createLoopThread] именно такой:
         * pthread_create у linuxX64, linuxArm64 и macosArm64 один и тот же.
         * Поэтому posixMain заводится явно, и linux/macos сажаются на него.
         */
        val nativeMain = getByName("nativeMain")
        val posixMain = create("posixMain") {
            dependsOn(nativeMain)
        }
        val posixTest = create("posixTest") {
            dependsOn(getByName("nativeTest"))
        }
        sourceSets
            .matching { it.name == "linuxMain" || it.name == "macosMain" }
            .configureEach { dependsOn(posixMain) }
        sourceSets
            .matching { it.name == "linuxTest" || it.name == "macosTest" }
            .configureEach { dependsOn(posixTest) }
    }

    eachNative {
        val staticTask = clangBuildStatic(target = konanTarget, name = "serialevent") {
            konanVersion.set(KOTLIN_VERSION)
            compileArgs("-std=gnu11", "-Wall")
            include(NATIVE_DIR)
            compileFile(EVENT_SRC)
            optimizationLevel(2)
        }
        staticTask.dependsOn(generateCinteropDef)
        staticTask.dependsOn(tasks.named("downloadKotlinNativeDistribution"))
        tasks
            .matching { it.name.startsWith("cinteropSerial_event") }
            .configureEach { dependsOn(generateCinteropDef) }
        tasks.findByName(compileTaskName)?.let { compileTask ->
            compileTask.dependsOn(staticTask)
            /*
             * См.serial-core: addStatic кладёт -include-binary <путь> в
             * freeCompilerArgs строкой, а klib встраивает архив внутрь
             * (included/libserialevent.a). Без inputs.file по содержимому
             * .a build cache вернёт старый klib — и тесты погонят старый
             * C-код.
             */
            compileTask.inputs.file(staticTask.staticFile)
        }

        binaries {
            compilations["main"].apply {
                addStatic(staticTask.staticFile)
                cinterops {
                    create("serial_event") {
                        defFile = cinteropDefFile
                        includeDirs(NATIVE_DIR.absolutePath)
                    }
                }
            }
        }
    }

    /*
     * JVM: то же C-ядро в динамической библиотеке, вызовы через FFM.
     * Отдельная библиотека от serial-core — иначе пришлось бы тащить в этот
     * модуль её internal-загрузчик.
     */
    val currentHost: KonanTarget = runCatching { HostManager.host }.getOrElse {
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
        clangBuildDynamic(target = target, name = "serialevent") {
            konanVersion.set(KOTLIN_VERSION)
            compileArgs("-std=gnu11", "-fPIC")
            include(NATIVE_DIR)
            compileFile(EVENT_SRC)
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
        tasks.register<Copy>("copySerialEvent${target.name}") {
            from(buildTask.dynamicFile)
            rename { "libserialevent.$extension" }
            into(JVM_NATIVE_DIR.get().dir("$osDirectory-$archDirectory"))
        }
    }

    tasks.named("jvmProcessResources", Copy::class.java).configure {
        dependsOn(jvmCopyTasks.values)
        from(JVM_NATIVE_DIR) {
            include("**/libserialevent.*")
            into("native")
        }
    }
}

/*
 * Подпись и публикация — те же правила, что у serial-core (см. ARCHITECTURE.md).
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
        artifactId = "serial-async",
        version = project.version.toString(),
    )

    pom {
        name.set("serial-async")
        description.set(
            "Event-driven and coroutine serial port layer for Kotlin Multiplatform: " +
                "one readiness loop (epoll/kqueue/WaitCommEvent) for many COM ports",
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
