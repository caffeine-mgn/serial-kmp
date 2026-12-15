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
 * Версия — простое целое (2, 3, …), без minor/patch. Берётся из `-Pversion=`
 * (ручной прогон), затем из имени тега (`GITHUB_REF_NAME` = 2 в
 * release-workflow), иначе — текущая версия разработки. Единая для всех
 * модулей.
 */
val releaseVersion = providers.gradleProperty("version").orNull
    ?: System.getenv("GITHUB_REF_NAME")?.takeIf { it.matches(Regex("[0-9]+")) }
    ?: "2"

subprojects {
    group = "pw.binom"
    version = releaseVersion

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        System.getProperty("serial.integration")?.let { systemProperty("serial.integration", it) }
    }

    /*
     * Полный формат исключений — и для JVM (Test), и для нативных тестов.
     * Нативная задача — KotlinNativeTest extends KotlinTest extends
     * AbstractTestTask, а НЕ Test: с `withType<Test>` FULL до них не доезжал,
     * и CI показывал «IllegalStateException at null:-1» без сообщения и стека,
     * хотя XML-отчёт всё содержал.
     */
    tasks.withType<org.gradle.api.tasks.testing.AbstractTestTask>().configureEach {
        testLogging {
            showStandardStreams = true
            events("passed", "failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showCauses = true
            showStackTraces = true
        }
    }
}
