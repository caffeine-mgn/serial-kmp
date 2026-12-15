/*
 * Сборочная логика, общая модулям.
 *
 * Здесь только задача генерации cinterop-.def: она нужна обоим модулям и
 * обязана быть ОТДЕЛЬНЫМ типом, а не doLast-замыканием в build.gradle.kts —
 * под configuration cache замыкания задачи не сериализуются.
 */
plugins {
    `kotlin-dsl`
}

repositories {
    mavenCentral()
}
