/*
 * Событийный слой готовности COM-портов: один цикл на N портов.
 *
 * Платформенные реализации — в одном файле, потому что контракт у всех один
 * («дескриптор → интерес»), а отличается только системный вызов ожидания:
 *
 *   Linux   — epoll
 *   macOS   — kqueue
 *   Windows — WaitCommEvent + WaitForMultipleObjects
 *
 * ## Почему на POSIX нет своего списка записей
 *
 * И epoll, и kqueue хранят интерес НА САМОМ дескрипторе: `epoll_ctl`/`kevent`
 * и есть список. Заводить здесь второй список «метка → интерес» значило бы
 * рассинхронизировать две структуры и брать мьютекс на каждую регистрацию.
 * Поэтому на POSIX цикл stateless: только системные вызовы.
 *
 * ## Почему на Windows список всё-таки есть
 *
 * Там у порта нет «fd» для массива ожидания — есть HANDLE и модель событий
 * линии. Поэтому на каждый порт заводим auto-reset event, армим его через
 * WaitCommEvent и ждём массивом этих событий. Список защищём мьютексом: его
 * трогают два потока — цикл (ждёт готовность) и корутины (ставят/снимают
 * порты на учёте). Снятая запись не освобождается сразу, а откладывается в
 * `dead`: массив ожидания построен ДО блокирующего вызова, и указатель на
 * запись может быть ещё нужен до конца этого вызова.
 *
 * ## Будильник
 *
 * Везде есть [serial_event_loop_wakeup]: pipe на POSIX и event на Windows.
 * Без него поток, заснувший в wait(), нельзя разбудить извне — регистрация
 * нового порта потерялась бы до следующего события линии.
 */
#include "serial_event.h"

#include <stdlib.h>
#include <string.h>

#if defined(_WIN32)

#include <windows.h>

#define SE_MAX_WAIT 64

typedef struct serial_event_entry {
    intptr_t handle;
    int events;
    HANDLE signal;
    OVERLAPPED ov;
    struct serial_event_entry *next;
} serial_event_entry_t;

struct serial_event_loop {
    HANDLE wake;
    CRITICAL_SECTION lock;
    serial_event_entry_t *entries;
    serial_event_entry_t *dead;
};

/* Маска линии: данные, опустошение выходного буфера, ошибка/разрыв линии. */
#define SE_COMM_MASK (EV_RXCHAR | EV_TXEMPTY | EV_ERR | EV_BREAK | EV_RLSD | EV_CTS)

serial_event_loop_t *serial_event_loop_create(void) {
    serial_event_loop_t *loop = (serial_event_loop_t *) calloc(1, sizeof(*loop));
    if (loop == NULL) return NULL;

    InitializeCriticalSectionAndSpinCount(&loop->lock, 4000);
    loop->wake = CreateEventW(NULL, /* bManualReset = */ FALSE, /* bInitialState = */ FALSE, NULL);
    if (loop->wake == NULL) {
        DeleteCriticalSection(&loop->lock);
        free(loop);
        return NULL;
    }
    return loop;
}

void serial_event_loop_destroy(serial_event_loop_t *loop) {
    if (loop == NULL) return;
    EnterCriticalSection(&loop->lock);
    for (serial_event_entry_t *entry = loop->entries; entry != NULL;) {
        serial_event_entry_t *next = entry->next;
        CloseHandle(entry->signal);
        free(entry);
        entry = next;
    }
    for (serial_event_entry_t *entry = loop->dead; entry != NULL;) {
        serial_event_entry_t *next = entry->next;
        CloseHandle(entry->signal);
        free(entry);
        entry = next;
    }
    LeaveCriticalSection(&loop->lock);

    DeleteCriticalSection(&loop->lock);
    if (loop->wake != NULL) CloseHandle(loop->wake);
    free(loop);
}

static serial_event_entry_t *se_find_locked(serial_event_loop_t *loop, intptr_t handle) {
    serial_event_entry_t *entry = loop->entries;
    while (entry != NULL) {
        if (entry->handle == handle) return entry;
        entry = entry->next;
    }
    return NULL;
}

/* Поставить порт на учёт ожидания события линии. Вызывается под мьютексом. */
static void se_arm(serial_event_entry_t *entry) {
    DWORD ignored = 0;
    ResetEvent(entry->signal);
    entry->ov.Offset = 0;
    entry->ov.OffsetHigh = 0;
    entry->ov.hEvent = entry->signal;
    WaitCommEvent((HANDLE) entry->handle, &ignored, &entry->ov);
}

/* Освободить отложенные записи. Вызывается под мьютексом в начале wait(). */
static void se_reap_locked(serial_event_loop_t *loop) {
    for (serial_event_entry_t *entry = loop->dead; entry != NULL;) {
        serial_event_entry_t *next = entry->next;
        CloseHandle(entry->signal);
        free(entry);
        entry = next;
    }
    loop->dead = NULL;
}

int serial_event_loop_add(serial_event_loop_t *loop, intptr_t handle, int events) {
    if (loop == NULL) return SERIAL_EVENT_ERR_ARG;

    EnterCriticalSection(&loop->lock);
    if (se_find_locked(loop, handle) != NULL) {
        LeaveCriticalSection(&loop->lock);
        return SERIAL_EVENT_ERR_ARG;
    }

    serial_event_entry_t *entry =
        (serial_event_entry_t *) calloc(1, sizeof(*entry));
    if (entry == NULL) {
        LeaveCriticalSection(&loop->lock);
        return SERIAL_EVENT_ERR_NOMEM;
    }

    entry->handle = handle;
    entry->events = events;
    entry->signal = CreateEventW(NULL, FALSE, FALSE, NULL);
    if (entry->signal == NULL) {
        free(entry);
        LeaveCriticalSection(&loop->lock);
        return SERIAL_EVENT_ERR_IO;
    }

    SetCommMask((HANDLE) handle, SE_COMM_MASK);
    se_arm(entry);

    entry->next = loop->entries;
    loop->entries = entry;
    LeaveCriticalSection(&loop->lock);
    return 0;
}

int serial_event_loop_update(serial_event_loop_t *loop, intptr_t handle, int events) {
    if (loop == NULL) return SERIAL_EVENT_ERR_ARG;
    EnterCriticalSection(&loop->lock);
    serial_event_entry_t *entry = se_find_locked(loop, handle);
    if (entry == NULL) {
        LeaveCriticalSection(&loop->lock);
        return SERIAL_EVENT_ERR_ARG;
    }
    entry->events = events;
    LeaveCriticalSection(&loop->lock);
    return 0;
}

int serial_event_loop_remove(serial_event_loop_t *loop, intptr_t handle) {
    if (loop == NULL) return SERIAL_EVENT_ERR_ARG;
    EnterCriticalSection(&loop->lock);
    serial_event_entry_t **link = &loop->entries;
    while (*link != NULL) {
        serial_event_entry_t *entry = *link;
        if (entry->handle == handle) {
            CancelIoEx((HANDLE) entry->handle, &entry->ov);
            *link = entry->next;
            entry->next = loop->dead;
            loop->dead = entry;
            LeaveCriticalSection(&loop->lock);
            return 0;
        }
        link = &entry->next;
    }
    LeaveCriticalSection(&loop->lock);
    return 0;
}

/*
 * Мгновенная готовность без ожидания: данные уже в очереди, либо выходной
 * буфер пуст (принимает запись). Нужна потому, что WaitCommEvent стреляет на
 * СОБЫТИЕ линии, а не на текущее состояние: порт уже с накопленными байтами
 * иначе уснул бы навсегда. Вызывается под мьютексом.
 */
static int se_ready_now(serial_event_entry_t *entry, int *out) {
    DWORD errors = 0;
    COMSTAT stat;
    if (!ClearCommError((HANDLE) entry->handle, &errors, &stat)) {
        *out = 0;
        return 0;
    }

    int events = 0;
    if ((entry->events & SERIAL_EV_IN) != 0 && stat.cbInQue > 0) events |= SERIAL_EV_IN;
    if ((entry->events & SERIAL_EV_OUT) != 0 && stat.cbOutQue == 0) events |= SERIAL_EV_OUT;
    if ((entry->events & SERIAL_EV_ERR) != 0 && (errors & CE_RXOVER) != 0) events |= SERIAL_EV_ERR;
    *out = events;
    return events != 0;
}

int serial_event_loop_wait(serial_event_loop_t *loop,
                           int timeout_ms,
                           intptr_t *handles,
                           int *events,
                           int max) {
    if (loop == NULL || max <= 0) return 0;
    int limit = max < SE_MAX_WAIT ? max : SE_MAX_WAIT;

    HANDLE waitHandles[SE_MAX_WAIT];
    serial_event_entry_t *order[SE_MAX_WAIT];
    int count = 0;
    int found = 0;

    EnterCriticalSection(&loop->lock);
    se_reap_locked(loop);

    for (serial_event_entry_t *entry = loop->entries;
         entry != NULL && count < SE_MAX_WAIT - 1;
         entry = entry->next) {
        int ready = 0;
        if (se_ready_now(entry, &ready) && found < limit) {
            handles[found] = entry->handle;
            events[found] = ready;
            found++;
        }
        waitHandles[count] = entry->signal;
        order[count] = entry;
        count++;
    }

    if (found == 0) {
        waitHandles[count] = loop->wake;
        count++;
    }
    LeaveCriticalSection(&loop->lock);

    if (found > 0) return found;

    DWORD result = WaitForMultipleObjects((DWORD) count, waitHandles, FALSE,
                                          timeout_ms < 0 ? INFINITE : (DWORD) timeout_ms);
    if (result == WAIT_TIMEOUT) return 0;
    if (result == WAIT_FAILED) return SERIAL_EVENT_ERR_IO;

    EnterCriticalSection(&loop->lock);
    found = 0;
    for (int i = 0; i < count - 1 && found < limit; i++) {
        if (WaitForSingleObject(order[i]->signal, 0) != WAIT_OBJECT_0) continue;
        int ready = 0;
        se_ready_now(order[i], &ready);
        /* Событие линии отработало — взводим заново, иначе порт уснёт. */
        se_arm(order[i]);
        if (ready != 0) {
            handles[found] = order[i]->handle;
            events[found] = ready;
            found++;
        }
    }
    LeaveCriticalSection(&loop->lock);
    return found;
}

void serial_event_loop_wakeup(serial_event_loop_t *loop) {
    if (loop == NULL || loop->wake == NULL) return;
    SetEvent(loop->wake);
}

#else /* POSIX: epoll на Linux, kqueue на macOS */

#include <errno.h>
#include <fcntl.h>
#include <unistd.h>

#if defined(__linux__)
#include <sys/epoll.h>
#elif defined(__APPLE__)
#include <sys/event.h>
#include <sys/time.h>
#else
#error "serial_event: POSIX-таргет без epoll/kqueue не поддерживается"
#endif

#define SE_MAX_WAIT 64

struct serial_event_loop {
    int wake_r;
    int wake_w;
#if defined(__linux__)
    int epfd;
#else
    int kq;
#endif
};

serial_event_loop_t *serial_event_loop_create(void) {
    serial_event_loop_t *loop = (serial_event_loop_t *) calloc(1, sizeof(*loop));
    if (loop == NULL) return NULL;

    loop->wake_r = -1;
    loop->wake_w = -1;

    int pipefd[2];
    if (pipe(pipefd) != 0) {
        free(loop);
        return NULL;
    }
    loop->wake_r = pipefd[0];
    loop->wake_w = pipefd[1];
    /* Будильник неблокирующий: wakeup() из другого потока не должен ждать. */
    fcntl(loop->wake_r, F_SETFL, O_NONBLOCK);
    fcntl(loop->wake_w, F_SETFL, O_NONBLOCK);

#if defined(__linux__)
    loop->epfd = epoll_create1(EPOLL_CLOEXEC);
    if (loop->epfd < 0) {
        serial_event_loop_destroy(loop);
        return NULL;
    }
    struct epoll_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.events = EPOLLIN;
    ev.data.fd = loop->wake_r;
    if (epoll_ctl(loop->epfd, EPOLL_CTL_ADD, loop->wake_r, &ev) != 0) {
        serial_event_loop_destroy(loop);
        return NULL;
    }
#else
    loop->kq = kqueue();
    if (loop->kq < 0) {
        serial_event_loop_destroy(loop);
        return NULL;
    }
    struct kevent change;
    EV_SET(&change, loop->wake_r, EVFILT_READ, EV_ADD, 0, 0, NULL);
    if (kevent(loop->kq, &change, 1, NULL, 0, NULL) != 0) {
        serial_event_loop_destroy(loop);
        return NULL;
    }
#endif
    return loop;
}

void serial_event_loop_destroy(serial_event_loop_t *loop) {
    if (loop == NULL) return;
#if defined(__linux__)
    if (loop->epfd >= 0) close(loop->epfd);
#else
    if (loop->kq >= 0) close(loop->kq);
#endif
    if (loop->wake_r >= 0) close(loop->wake_r);
    if (loop->wake_w >= 0) close(loop->wake_w);
    free(loop);
}

#if defined(__linux__)

/*
 * Интерес → маска epoll. ERR/HUP отдельно не запрашиваются: epoll сообщает
 * их всегда, когда они есть.
 */
static int se_apply(serial_event_loop_t *loop, intptr_t handle, int interest, int is_add) {
    int mask = 0;
    if ((interest & SERIAL_EV_IN) != 0) mask |= EPOLLIN;
    if ((interest & SERIAL_EV_OUT) != 0) mask |= EPOLLOUT;

    struct epoll_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.events = (unsigned int) mask;
    ev.data.fd = (int) handle;

    int op = is_add ? EPOLL_CTL_ADD : EPOLL_CTL_MOD;
    if (epoll_ctl(loop->epfd, op, (int) handle, &ev) != 0) return SERIAL_EVENT_ERR_IO;
    return 0;
}

static int se_drop(serial_event_loop_t *loop, intptr_t handle) {
    /* ENOENT здесь — норма: remove идемпотентен (отмена корутины гонится
     * с закрытием порта). */
    if (epoll_ctl(loop->epfd, EPOLL_CTL_DEL, (int) handle, NULL) != 0 && errno != ENOENT) {
        return SERIAL_EVENT_ERR_IO;
    }
    return 0;
}

#else /* kqueue */

static int se_apply(serial_event_loop_t *loop, intptr_t handle, int interest, int is_add) {
    /*
     * kqueue-фильтры READ/WRITE ставятся и снимаются раздельно: если интерес
     * к фильтру пропал — снимаем (EV_DELETE), иначе порт продолжал бы будить
     * на чужую готовность.
     *
     * Смены шлём ПО ОДНОЙ: при eventlist == NULL kevent возвращает -1 на
     * первой же ошибке и остальные смены не обрабатывает, так что одним
     * вызовом «ADD READ + DELETE WRITE» можно было потерять ADD.
     *
     * ENOENT (EV_DELETE фильтра, которого не было) — норма: порт регистрируется
     * только с одним интересом, и второй фильтр у него никогда не ставился.
     * `is_add` здесь не нужен: EV_ADD пере-добавление и так модифицирует.
     */
    const short filters[2] = { EVFILT_READ, EVFILT_WRITE };
    const int wanted[2] = {
        (interest & SERIAL_EV_IN) != 0 ? 1 : 0,
        (interest & SERIAL_EV_OUT) != 0 ? 1 : 0,
    };
    (void) is_add;
    for (int i = 0; i < 2; i++) {
        struct kevent change;
        short flags = wanted[i] != 0 ? (short) (EV_ADD | EV_ENABLE) : (short) EV_DELETE;
        EV_SET(&change, handle, filters[i], flags, 0, 0, NULL);
        if (kevent(loop->kq, &change, 1, NULL, 0, NULL) != 0 && errno != ENOENT) {
            return SERIAL_EVENT_ERR_IO;
        }
    }
    return 0;
}

static int se_drop(serial_event_loop_t *loop, intptr_t handle) {
    /*
     * Смены по одной (см. se_apply): при eventlist == NULL kevent обрывается
     * на первой же ошибке, и ENOENT от несуществующего фильтра не дал бы
     * снять второй — а он мог быть установлен и продолжал бы будить цикл.
     * ENOENT здесь — норма (remove идемпотентен).
     */
    const short filters[2] = { EVFILT_READ, EVFILT_WRITE };
    for (int i = 0; i < 2; i++) {
        struct kevent change;
        EV_SET(&change, handle, filters[i], EV_DELETE, 0, 0, NULL);
        if (kevent(loop->kq, &change, 1, NULL, 0, NULL) != 0 && errno != ENOENT) {
            return SERIAL_EVENT_ERR_IO;
        }
    }
    return 0;
}

#endif

int serial_event_loop_add(serial_event_loop_t *loop, intptr_t handle, int events) {
    if (loop == NULL) return SERIAL_EVENT_ERR_ARG;
    return se_apply(loop, handle, events, 1);
}

int serial_event_loop_update(serial_event_loop_t *loop, intptr_t handle, int events) {
    if (loop == NULL) return SERIAL_EVENT_ERR_ARG;
    return se_apply(loop, handle, events, 0);
}

int serial_event_loop_remove(serial_event_loop_t *loop, intptr_t handle) {
    if (loop == NULL) return SERIAL_EVENT_ERR_ARG;
    return se_drop(loop, handle);
}

/* Вычитать будильник: иначе он продолжал бы будить на пустом pipe. */
static void se_drain_wake(serial_event_loop_t *loop) {
    char buffer[64];
    while (read(loop->wake_r, buffer, sizeof(buffer)) > 0) {
        /* вычитываем до конца */
    }
}

int serial_event_loop_wait(serial_event_loop_t *loop,
                           int timeout_ms,
                           intptr_t *handles,
                           int *events,
                           int max) {
    if (loop == NULL || max <= 0) return 0;
    int limit = max < SE_MAX_WAIT ? max : SE_MAX_WAIT;

#if defined(__linux__)
    struct epoll_event ready[SE_MAX_WAIT];
    int requested = limit < SE_MAX_WAIT ? limit : SE_MAX_WAIT;
    int count = epoll_wait(loop->epfd, ready, requested, timeout_ms);
    if (count < 0) {
        /* EINTR — не ошибка: прервали будильником или сигналом. */
        return errno == EINTR ? 0 : SERIAL_EVENT_ERR_IO;
    }

    int found = 0;
    for (int i = 0; i < count && found < limit; i++) {
        intptr_t handle = ready[i].data.fd;
        if (handle == loop->wake_r) {
            se_drain_wake(loop);
            continue;
        }
        int result = 0;
        if ((ready[i].events & (EPOLLIN | EPOLLRDHUP)) != 0) result |= SERIAL_EV_IN;
        if ((ready[i].events & EPOLLOUT) != 0) result |= SERIAL_EV_OUT;
        if ((ready[i].events & EPOLLERR) != 0) result |= SERIAL_EV_ERR;
        if ((ready[i].events & EPOLLHUP) != 0) result |= SERIAL_EV_HUP;
        if (result == 0) result = SERIAL_EV_IN;

        handles[found] = handle;
        events[found] = result;
        found++;
    }
    return found;
#else
    struct kevent ready[SE_MAX_WAIT];
    struct timespec timeout;
    struct timespec *timeoutPtr = NULL;
    if (timeout_ms >= 0) {
        timeout.tv_sec = timeout_ms / 1000;
        timeout.tv_nsec = (long) (timeout_ms % 1000) * 1000000L;
        timeoutPtr = &timeout;
    }

    int count = kevent(loop->kq, NULL, 0, ready, (unsigned int) limit, timeoutPtr);
    if (count < 0) return SERIAL_EVENT_ERR_IO;

    int found = 0;
    for (int i = 0; i < count && found < limit; i++) {
        intptr_t handle = ready[i].ident;
        if (handle == loop->wake_r) {
            se_drain_wake(loop);
            continue;
        }
        int result = 0;
        if (ready[i].filter == EVFILT_READ) result |= SERIAL_EV_IN;
        if (ready[i].filter == EVFILT_WRITE) result |= SERIAL_EV_OUT;
        if ((ready[i].flags & EV_ERROR) != 0) result |= SERIAL_EV_ERR;
        if ((ready[i].flags & EV_EOF) != 0) result |= SERIAL_EV_HUP;
        if (result == 0) result = SERIAL_EV_IN;

        handles[found] = handle;
        events[found] = result;
        found++;
    }
    return found;
#endif
}

void serial_event_loop_wakeup(serial_event_loop_t *loop) {
    if (loop == NULL || loop->wake_w < 0) return;
    char byte = 'w';
    /*
     * EAGAIN здесь — не ошибка: pipe полон, значит будильник уже звенел и
     * поток ещё не успел вычитать. Повторная запись только шумела бы.
     */
    ssize_t ignored = write(loop->wake_w, &byte, 1);
    (void) ignored;
}

#endif /* _WIN32 */
