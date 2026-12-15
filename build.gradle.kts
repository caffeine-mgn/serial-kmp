/*
 * Общие настройки всех модулей serial-kmp.
 *
 * Правила и решения — в ARCHITECTURE.md. Модули: serial-core (блокирующий
 * API + C-ядро), serial-async (корутины/событийный слой поверх core).
 */
plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kn.clang) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.vanniktech.maven.publish) apply false
}

/*
 * Версия берётся из `-Pversion=` (ручной прогон), затем из имени тега
 * (`GITHUB_REF_NAME` = 1.0.0 в release-workflow), иначе — текущая версия
 * разработки. Единая для всех модулей.
 */
val releaseVersion = providers.gradleProperty("version").orNull
    ?: System.getenv("GITHUB_REF_NAME")?.takeIf { it.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+.*")) }
    ?: "1.0.0"

subprojects {
    group = "pw.binom"
    version = releaseVersion

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        System.getProperty("serial.integration")?.let { systemProperty("serial.integration", it) }
        testLogging {
            showStandardStreams = true
            events("passed", "failed", "skipped")
        }
    }
}
