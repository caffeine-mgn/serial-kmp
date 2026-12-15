#ifndef SERIAL_EVENT_H
#define SERIAL_EVENT_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Событийный слой готовности COM-портов: один цикл на N портов.
 *
 * ## Зачем
 *
 * Блокирующий `serial_read` с таймаутом годится для одного порта. Как только
 * портов много, «спать по очереди» означает терять время: каждый порт ждёт
 * свой таймаут, даже когда данные пришли по другому. Нужен один вызов ожидания
 * на все дескрипторы — то, что делает epoll/kqueue/WaitCommEvent.
 *
 * ## Почему не готовый селектор из pw.binom.net
 *
 * Там `NativeSelector` на Windows — wepoll (IOCP + AFD), он для сокетов, и
 * comm-handle туда не встанет. JVM-селектор требует FFM и JDK 22+. Поэтому
 * слой самодостаточный: только «метка + дескриптор», без всякой сети.
 *
 * ## Платформы
 *
 *   Linux   — epoll
 *   macOS   — kqueue
 *   Windows — WaitCommEvent + WaitForMultipleObjects
 *
 * Везде есть [serial_event_loop_wakeup]: без него поток, заснувший в wait(),
 * не разбудить извне (классическая потеря бодрствования).
 */

/* Флаги готовности. Комбинируются поразрядно. */
#define SERIAL_EV_IN  (1 << 0) /* есть данные на чтение */
#define SERIAL_EV_OUT (1 << 1) /* буфер линии принимает запись */
#define SERIAL_EV_ERR (1 << 2) /* ошибка линии (переполнение, framing, ...) */
#define SERIAL_EV_HUP (1 << 3) /* линия оборвалась / порт закрыт */

/* Коды ошибок: результат < 0 означает ошибку. */
#define SERIAL_EVENT_ERR_ARG   (-1) /* нет такого дескриптора / уже на учёте */
#define SERIAL_EVENT_ERR_NOMEM (-2) /* не хватило памяти */
#define SERIAL_EVENT_ERR_IO    (-3) /* отказ системного вызова */

typedef struct serial_event_loop serial_event_loop_t;

/*
 * Создать цикл. Возвращ NULL при нехватке ресурсов.
 *
 * Деструктор — [serial_event_loop_destroy]: освобождает сам цикл и все
 * записи, но НЕ дескрипторы портов (владельцы их закрывают сами).
 */
serial_event_loop_t *serial_event_loop_create(void);

void serial_event_loop_destroy(serial_event_loop_t *loop);

/*
 * Поставить дескриптор на учёт с интересом [events] (SERIAL_EV_IN | ...).
 * Повторный add того же дескриптора — ошибка (EINVAL).
 * Возвращает 0 либо отрицательный код ошибки.
 */
int serial_event_loop_add(serial_event_loop_t *loop, intptr_t handle, int events);

/*
 * Сменить интерес уже учтённого дескриптора. Отрицательный код, если
 * дескриптора нет на учёте.
 */
int serial_event_loop_update(serial_event_loop_t *loop, intptr_t handle, int events);

/*
 * Снять с учёта. Если дескриптора нет — 0 (идемпотентно): отмена корутины
 * и закрытие порта идут параллельно, и «уже снято» здесь не ошибка.
 */
int serial_event_loop_remove(serial_event_loop_t *loop, intptr_t handle);

/*
 * Ждать готовности. Заполняет [handles]/[events] до [max] записей.
 *
 * Возвращает число заполненных записей, 0 — таймаут, <0 — ошибка.
 * [timeout_ms] < 0 — ждать без ограничения, 0 — не ждать (опрос).
 *
 * Дескрипторы из [handles] — те же значения, что передавались в add/update.
 */
int serial_event_loop_wait(serial_event_loop_t *loop,
                           int timeout_ms,
                           intptr_t *handles,
                           int *events,
                           int max);

/*
 * Разбудить [serial_event_loop_wait] из другого потока.
 *
 * Без этого вызова регистрация нового дескриптора могла бы потеряться:
 * поток уже спит в wait(), а событие по только что добавленному дескриптору
 * не придёт (уровневый триггер сработает, но только на следующем опросе).
 */
void serial_event_loop_wakeup(serial_event_loop_t *loop);

#ifdef __cplusplus
}
#endif

#endif /* SERIAL_EVENT_H */
