# ARCHITECTURE.md — правила и решения по serial-kmp

Этот файл — источник истины для сборки и API. **Агент, работающий над
репозиторием, обязан следовать ему** (см. [AGENTS.md](./AGENTS.md)).
Решение, зафиксированное здесь, не пересматривается по ходу задачи: если
оно стало мешать — сначала правится этот файл (с обоснованием), потом код.

---

## 1. Состав проекта

Два Gradle-модуля, публикация в Maven Central под `pw.binom`:

| Модуль | Артефакт | Что внутри |
|---|---|---|
| `:serial-core` | `pw.binom:serial-core` | Блокирующий API `SerialPort` + C-ядро `serial_core.c` |
| `:serial-async` | `pw.binom:serial-async` | Корутины/Flow поверх `SerialPort`: `suspend`-чтение/запись, `SerialEventLoop` + событийное C-ядро `serial_event.c` |

`serial-async` зависит от `serial-core`, `kotlinx-coroutines-core` и
`kotlinx.atomicfu` (блокировка таблиц ожидающих: на JVM — `synchronized`,
на нативе — мьютекс; своих спинлоков не пишем). Обратной зависимости нет:
core ничего не знает про корутины.

`serial_event.c` лежит в `serial-async/src/nativeCore/`: событийный слой
самодостаточен и не тянет за собой core-инфраструктуру (у него свой
cinterop-def и свой JVM-загрузчик `libserialevent`).

### Почему не один модуль

Блокирующий API нужен там, где корутин нет или дорого (скрипты, тесты,
сервисный код без `Dispatchers`). Событийный слой тянет coroutines —
тащить её в core значило бы обязать каждого потребителя.

### Старая координата `pw.binom:serial`

Забита намеренно: `1.0.1` в Central остаётся как есть, новая публикация идёт
под новыми именами. Пустой POM-агрегат ради совместимости не делается.

### Версии

Версия — **простое целое** (`2`, `3`, …), без minor/patch. Её задаёт тег:
`release.yml` ловит `[0-9]+`, а корневой `build.gradle.kts` берёт
`GITHUB_REF_NAME`, если он — целое. Иначе (локальная сборка) — `2`.

Первая публикация под новыми именами — версия `2`: старый `serial` уже
занимал `1.x`, и «2» продолжает счёт, а не начинает его заново.

---

## 2. Цели и версия Kotlin

- Kotlin **2.5.0**.
- Цели: `jvm`, `linuxX64`, `linuxArm64`, `mingwX64`, `macosArm64`.
- **`macosX64` больше нет**: Kotlin 2.5 убрал таргет из дистрибутива
  (`konan/targets/macos_x64` отсутствует, DSL `macosX64()` — deprecated-level
  ERROR). Следовательно, нет и JVM-библиотеки под `darwin-x64`.
- iOS/Android не планируются: к COM-порту там не подступиться.

---

## 3. Нативный слой

Два C-ядра, по одному на модуль:

- `serial-core/src/nativeCore/serial_core.{c,h}` — блокирующие операции:
  `serial_open/read/write/flush/drain/close/list/error_text`;
- `serial-async/src/nativeCore/serial_event.{c,h}` — событийный слой
  готовности (см. §5).

Правила:

1. **Одно C-ядро на все платформы.** Ветки `#ifdef` только внутри C, где
   иначе нельзя (POSIX termios vs Win32 DCB, poll vs WaitCommEvent).
   Kotlin-код не содержит платформенных веток.
2. **JVM берёт символы через FFM**, а не через JNI. Обоснование: JNI-мост
   держит `jni.h`/`jni_md.h` и заставляет провижинить чужие заголовки при
   кросс-сборке на macOS; FFM не требует ни одного JNI-заголовка, а вызов
   идёт без JNI-переходов (дешевле на блокирующих вызовах с таймаутом).
   Цена: потребителю JVM нужен **JDK 22+** (`java.lang.foreign` финален там).
   Байткод при этом остаётся 17 — классы FFM просто не грузятся на 17.
3. **JVM-библиотеки** `libserialcore.{so,dylib,dll}` и
   `libserialevent.{so,dylib,dll}` собираются в путь `native/<os>-<arch>/`
   внутри соответствующего jar и распаковываются во временный каталог при
   первом обращении (`SerialCore`/`JvmNativeEventLoop`, по загрузчику на
   модуль). В аргумент `ADDRESS` FFM heap-сегмент не годится — массивы
   копируются в нативный сегмент confined-арены на вызов.
4. **Native-таргеты**: то же C-ядро компилируется в статический архив
   (`clangBuildStatic`, kn-clang) и линкуется в klib; cinterop-def
   генерируется с абсолютными путями. Потребителю не нужен компилятор C.
5. Handle непрозрачен: POSIX — `fd`, Windows — `HANDLE` в `intptr_t`.
   Наружу отдаётся как `Long` (`SerialPort.rawHandle`) — событийный слой
   по нему регистрирует порт.

---

## 4. Блокирующий API (`serial-core`)

`SerialPort` — как был: `read/write/flush/drain/reconfigure/close`,
ошибки — `SerialException` (sealed). Добавляется:

- `SerialPort.rawHandle: Long` — дескриптор для событийного слоя;
  после `reconfigure` меняется (порт переоткрывается) — это документировано.

Семантика таймаутов не меняется: `read` возвращает 0 при таймауте,
`write` бросает `SerialWriteTimeoutException` при неполной записи.

### Неблокирующий режим

Реализован на всех целях, потому что C-ядро общее:

- POSIX: fd всегда открыт с `O_NONBLOCK`, блокирует только `poll` с таймаутом;
  `readTimeoutMs = 0` → `poll(..., 0)` → немедленный возврат.
- Windows: `FILE_FLAG_OVERLAPPED` + `WaitForSingleObject(event, timeoutMs)`;
  `0` → немедленный опрос и `CancelIoEx`.

---

## 5. Событийный слой (`serial-async`)

### C-часть: `serial_event.c`

Один цикл на N портов — тот же приём, что в `net` (`net-core`:
epoll/kqueue/wepoll, `SelectorDispatcher.awaitRaw(fd, interest)`), но
самодостаточный: `serial-async` не зависит от `pw.binom.net`.

Реализации по платформам:

| Платформа | Механизм |
|---|---|
| Linux | `epoll` |
| macOS | `kqueue` |
| Windows | `WaitCommEvent` + `WaitForMultipleObjects` |

Причины не брать `net-core`:

- на Windows `NativeSelector` — wepoll (IOCP + AFD), он для сокетов;
  comm-handle туда не встанет;
- JVM-селектор `net` требует FFM и JDK 22+, а `createSelector()` тянет
  за собой выбор транспорта — лишний контракт для библиотеки про COM-порт;
- зависимость от `pw.binom.net:*` превращает «COM-порт» в «COM-порт + сеть».

Интерфейс C-слоя — дескриптор плюс интерес:

```c
serial_event_loop_t *serial_event_loop_create(void);
int serial_event_loop_add(serial_event_loop_t *, intptr_t handle, int events);
int serial_event_loop_update(serial_event_loop_t *, intptr_t handle, int events);
int serial_event_loop_remove(serial_event_loop_t *, intptr_t handle);
int serial_event_loop_wait(serial_event_loop_t *, int timeout_ms,
                           intptr_t *handles, int *events, int max);
void serial_event_loop_wakeup(serial_event_loop_t *);
```

Флаги готовности: `SERIAL_EV_IN`, `SERIAL_EV_OUT`, `SERIAL_EV_ERR`,
`SERIAL_EV_HUP`. Таймаут: `< 0` — ждать без ограничения, `0` — не ждать
(немедленный опрос), иначе — ждать до указанной мс.

### Kotlin-часть

Два уровня, оба в `serial-async`:

1. **Низкий** — `SerialSelector`: тонкая обёртка над C-циклом
   (`register`/`update`/`unregister`/`await`/`awaitInto`/`wakeup`).
   Для тех, кто хочет свой цикл.
2. **Высокий** — `SerialEventLoop`: владеет одним потоком, который крутит
   `wait()`, и картой ожидающих корутин. API:

```kotlin
class SerialEventLoop(name: String = "serial-event") : AutoCloseable
suspend fun awaitReadable(port: SerialPort)
suspend fun awaitWritable(port: SerialPort)
suspend fun readAtMost(port: SerialPort, dst: ByteArray, offset: Int, size: Int, timeoutMs: Int): Int
suspend fun writeSuspending(port: SerialPort, src: ByteArray, offset: Int, size: Int)
fun readFlow(port: SerialPort, chunkSize: Int = 256): Flow<ByteArray>
```

Правила:

- **Два потока, не один.** Поток-цикл только спит в `wait()`; корутины
  исполняются на `Dispatchers.Default`. В одном потоке — дедлок
  (проверено в `net`). Поток платформенный: `expect fun createLoopThread`
  → `Thread` на JVM, `pthread_create` на linux/macos (общий `posixMain`
  source set — дефолтный шаблон иерархии posix-предка не даёт),
  `CreateThread` на mingw.
- **Отмена корутины снимает регистрацию.** Иначе номер дескриптора
  переиспользуется ядром и новое событие будит мёртвую корутину.
- **Регистрация и постановка ожидания — под одной блокировкой**, а снятие
  регистрации — до `resume`: иначе возобновлённая корутина успела бы
  перерегистрироваться под уже снятый дескриптор и повисла бы.
- **`readFlow` отдаёт чанки**, а не байты по одному: аллокация на каждый
  байт убивает пропускную способность.
- Таймаут остаётся параметром suspend-функции (`readAtMost`), а не только
  `withTimeout`: на нативе отмена срабатывает между точками приостановки.

---

## 6. Сборка и CI

- Gradle **9.9.4** (wrapper). Сборка дружит с configuration cache:
  она включена в `gradle.properties`, поэтому замыкания задач не должны
  захватывать скриптовые объекты — головная боль вроде генерации
  cinterop-`.def` вынесена в тип задачи `GenerateCinteropDef` в `buildSrc`.
  Пути в `.def` пишутся ТОЛЬКО с прямыми слэшами: парсер `.def` съедает
  обратный слэш как escape (`D:\a\...` → `D:a...`, clang: file not found).
- kn-clang требует JVM 21 для компиляции C; FFM-код компилируется
  тулчейном 25 (`jvmToolchain(25)`), байткод — 17. Так сделано в `net`;
  здесь то же правило.
- `ci.yml` — три джобы, на каждой JVM-тесты плюс нативные тесты СВОЕЙ
  платформы: ubuntu — `linuxX64Test` + `jvmTest` + ktlint/detekt; macos —
  компиляция всех native-klib + `macosArm64Test` + `jvmTest`; windows —
  `mingwX64Test` + `jvmTest`. На Windows виртуальной пары COM-портов нет
  (socat в образе раннера отсутствует, и `/tmp/ttyA` всё равно не
  открывается: `serial_open` строит `\\.\tmp/ttyA`, а device-namespace не
  видит файловых путей), поэтому windows-джоба гоняет `jvmTest` БЕЗ
  `-Dserial.integration=true` — класс интеграционных тестов выключен
  `@EnabledIfSystemProperty`. Забавно, но флаг там всё равно не прошёл бы:
  pwш рвёт `-Dprop.value=true` на два аргумента (`-Dprop` + `.value=true`,
  точка не входит в имя параметра PowerShell) — лечится кавычками.
- **JVM-либы на windows-хосте — только windows-x64:** кросс-линковка linux .so
  с него ломается (lld из konan-llvm-windows собран без zlib и спотыкается о
  zlib-сжатые `.debug_*`-секции crt-объектов linux-sysroot). Jar на
  windows-джобе нужен лишь для тестов (загрузчик выбирает либу по os.name);
  полный jar (все ОС) собирается на macOS в release.yml.
- `release.yml`: **одна** macOS-джоба публикует всё — Apple-таргеты
  компилируются только на macOS-хосте, linux/mingw кросс-собираются
  оттуда же. Linux-джоба ничего не публикует.
- Интеграционные тесты открывают pty-пару через `socat`
  (`/tmp/ttyA`, `/tmp/ttyB`); без неё тесты пропускаются сами.
- **Костыль kn-clang:** `addStatic` кладёт `-include-binary <путь>` в
  `freeCompilerArgs` строкой, а klib встраивает `.a` внутрь себя
  (`included/lib<name>.a`). Gradle по одной и той же строке аргумента
  считает compile-задачу UP-TO-DATE и возвращает из build cache СТАРЫЙ
  klib со старым C-кодом. Поэтому `.a` объявлен входом compile-задачи
  (`inputs.file(staticTask.staticFile)`) в обоих модулях — без этого
  тесты гоняют артефакты до свежих правок C.

---

## 7. Соглашения кода

- `ktlint` + `detekt` — как в остальных `caffeine-mgn/*`: формат перед
  коммитом (`./gradlew ktlintFormat`).
- Комментарии — по-русски, объясняют **почему**, а не что.
- Публичный API документируется KDoc с семантикой таймаутов и отмены.
