/*
 * How long does a video frame take over the loopback TCP between Android Auto and tesmaps, and does TCP_QUICKACK help?
 *
 * The writer sends frames as Android Auto does: 60 per second, one write for each fragment of at most 16 KB, on a
 * socket that has Nagle's algorithm on or off. The reader behaves like AapSession: it reads whatever is there, and
 * answers each complete frame with an acknowledgement of AAP (39 bytes), at once or later (flow control).
 *
 * Prints for each frame size the time from the first write to the last byte, and the distance of complete frames.
 * Usage: ackdelay [frames per size, default 300]
 */
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/utsname.h>
#include <time.h>
#include <unistd.h>

#define MAX_FRAMES 4000
#define FRAGMENT 16384
#define OVERHEAD 29 /* One TLS record with AES-GCM. */
#define FRAME_NS (1000000000LL / 60)

struct run {
    int nodelay;     /* The writer has Nagle's algorithm switched off. */
    int quickack;    /* The reader sets TCP_QUICKACK after each read. */
    int ack_after_ms;/* 0: answer a frame at once. -1: never. */
    int split;       /* Header and body of a fragment in two writes. */
    int slow_us;     /* What the reader does with each read, such as decrypting it. */
    int size, frames;
    int writer, reader;
    int64_t begun[MAX_FRAMES], done[MAX_FRAMES];
    int64_t reads, quick_ns, busy_ns;
};

static int64_t now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000000LL + t.tv_nsec;
}

static void sleep_until(int64_t at) {
    struct timespec t = {at / 1000000000LL, at % 1000000000LL};
    while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &t, NULL) == EINTR) {}
}

static int64_t cpu_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &t);
    return t.tv_sec * 1000000000LL + t.tv_nsec;
}

static void busy(int64_t ns) {
    int64_t end = now_ns() + ns;
    while (now_ns() < end) {}
}

static void check(int ok, const char *what) {
    if (!ok) { perror(what); exit(1); }
}

static void write_all(int fd, const uint8_t *data, int size) {
    while (size > 0) {
        ssize_t n = write(fd, data, size);
        check(n > 0, "write");
        data += n;
        size -= n;
    }
}

static int fragments(int size) { return (size + FRAGMENT - 1) / FRAGMENT; }

/* Bytes on the wire for one frame: headers of 4 bytes, 8 for the first of several fragments. */
static int wire_size(int size) {
    int n = fragments(size);
    return size + n * (4 + OVERHEAD) + (n > 1 ? 4 : 0);
}

static void *writer(void *arg) {
    struct run *r = arg;
    static uint8_t buffer[FRAGMENT + 64];
    int64_t start = now_ns() + 50000000;
    for (int i = 0; i < r->frames; i++) {
        sleep_until(start + i * FRAME_NS);
        r->begun[i] = now_ns();
        for (int at = 0; at < r->size; at += FRAGMENT) {
            int body = (r->size - at < FRAGMENT ? r->size - at : FRAGMENT) + OVERHEAD;
            int header = at == 0 && r->size > FRAGMENT ? 8 : 4;
            busy(20000); /* Encrypting the fragment. */
            __atomic_add_fetch(&r->busy_ns, 20000, __ATOMIC_RELAXED);
            if (r->split) {
                write_all(r->writer, buffer, header);
                write_all(r->writer, buffer, body);
            } else {
                write_all(r->writer, buffer, header + body);
            }
        }
    }
    return NULL;
}

/* The answers of flow control: each one [ack_after_ms] after its frame is complete. */
static void *late_acks(void *arg) {
    struct run *r = arg;
    uint8_t ack[39] = {0};
    for (int i = 0; i < r->frames; i++) {
        while (__atomic_load_n(&r->done[i], __ATOMIC_ACQUIRE) == 0) sleep_until(now_ns() + 500000);
        sleep_until(r->done[i] + r->ack_after_ms * 1000000LL);
        write_all(r->reader, ack, sizeof ack);
    }
    return NULL;
}

static void *drain(void *arg) {
    struct run *r = arg;
    uint8_t buffer[4096];
    while (read(r->writer, buffer, sizeof buffer) > 0) {}
    return NULL;
}

static void read_frames(struct run *r) {
    static uint8_t buffer[128 * 1024]; /* As in AapConnection. */
    uint8_t ack[39] = {0};
    int64_t total = 0;
    int one = 1, frame = 0, wire = wire_size(r->size);
    while (frame < r->frames) {
        ssize_t n = read(r->reader, buffer, sizeof buffer);
        check(n > 0, "read");
        r->reads++;
        if (r->quickack) {
            int64_t before = now_ns();
            check(setsockopt(r->reader, IPPROTO_TCP, TCP_QUICKACK, &one, sizeof one) == 0, "TCP_QUICKACK");
            r->quick_ns += now_ns() - before;
        }
        busy(r->slow_us * 1000LL);
        __atomic_add_fetch(&r->busy_ns, r->slow_us * 1000LL, __ATOMIC_RELAXED);
        total += n;
        while (frame < r->frames && total >= (int64_t)(frame + 1) * wire) {
            __atomic_store_n(&r->done[frame], now_ns(), __ATOMIC_RELEASE);
            frame++;
            if (r->ack_after_ms == 0) write_all(r->reader, ack, sizeof ack);
        }
    }
}

static int by_value(const void *a, const void *b) {
    double x = *(const double *)a, y = *(const double *)b;
    return (x > y) - (x < y);
}

static void measure(struct run *r) {
    int one = 1;
    struct sockaddr_in address = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    socklen_t length = sizeof address;
    int listener = socket(AF_INET, SOCK_STREAM, 0);
    check(bind(listener, (struct sockaddr *)&address, length) == 0, "bind");
    check(listen(listener, 1) == 0, "listen");
    check(getsockname(listener, (struct sockaddr *)&address, &length) == 0, "getsockname");
    r->reader = socket(AF_INET, SOCK_STREAM, 0); /* tesmaps connects to Android Auto's server. */
    check(connect(r->reader, (struct sockaddr *)&address, length) == 0, "connect");
    r->writer = accept(listener, NULL, NULL);
    check(r->writer >= 0, "accept");
    setsockopt(r->reader, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    if (r->nodelay) setsockopt(r->writer, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);

    pthread_t threads[3];
    int64_t cpu = cpu_ns();
    pthread_create(&threads[0], NULL, drain, r);
    pthread_create(&threads[1], NULL, writer, r);
    if (r->ack_after_ms > 0) pthread_create(&threads[2], NULL, late_acks, r);
    read_frames(r);
    pthread_join(threads[1], NULL);
    if (r->ack_after_ms > 0) pthread_join(threads[2], NULL);
    cpu = cpu_ns() - cpu - r->busy_ns; /* Both sides, without the pretended work. */
    shutdown(r->reader, SHUT_RDWR);
    pthread_join(threads[0], NULL);
    close(r->reader);
    close(r->writer);
    close(listener);

    /* The kernel acknowledges the start of a connection at once, so the first frames do not count. */
    static double delay[MAX_FRAMES], gap[MAX_FRAMES];
    int n = 0;
    for (int i = 30; i < r->frames; i++, n++) {
        delay[n] = (r->done[i] - r->begun[i]) / 1e6;
        gap[n] = (r->done[i] - r->done[i - 1]) / 1e6;
    }
    qsort(delay, n, sizeof *delay, by_value);
    qsort(gap, n, sizeof *gap, by_value);
    printf(" %6d %9.2f %7.2f %7.2f %9.1f %6.1f %8.2f %7.1f", r->size, delay[n / 2], delay[n * 95 / 100], delay[n - 1],
           gap[n * 95 / 100], gap[n - 1], (double)r->reads / r->frames, cpu / 1e3 / r->frames);
    if (r->quickack) printf(" %10.1f", r->quick_ns / 1e3 / r->frames);
    printf("\n");
    fflush(stdout);
}

int main(int argc, char **argv) {
    static const int sizes[] = {4000, 12000, 16000, 17000, 22000, 32000, 40000};
    static const struct { const char *name; int nodelay, ack_after_ms, split, slow_us; } cases[] = {
        {"Nagle on, each frame answered at once (as before flow control)", 0, 0, 0, 30},
        {"Nagle on, each frame answered after 10 ms (flow control, calm link)", 0, 10, 0, 30},
        {"Nagle on, each frame answered after 20 ms (flow control)", 0, 20, 0, 30},
        {"Nagle on, each frame answered after 50 ms (flow control, slower link)", 0, 50, 0, 30},
        {"Nagle on, never answered (flow control, link gone)", 0, -1, 0, 30},
        {"Nagle on, header and body in two writes, answered at once", 0, 0, 1, 30},
        {"Nagle off at the writer, answered at once", 1, 0, 0, 30},
    };
    static struct run r;
    struct utsname os;
    uname(&os);
    int frames = argc > 1 ? atoi(argv[1]) : 300;
    check(frames > 30 && frames <= MAX_FRAMES, "frames: 31 to 4000");
    printf("%s %s %s, %d frames for each size\n", os.sysname, os.release, os.machine, frames);
    for (unsigned c = 0; c < sizeof cases / sizeof *cases; c++) {
        for (int quickack = 0; quickack <= 1; quickack++) {
            printf("\n%s, TCP_QUICKACK %s\n", cases[c].name, quickack ? "after each read" : "off");
            printf("  bytes  delay p50     p95     max   gap p95    max reads/fr  cpu us%s\n", quickack ? "  in option" : "");
            for (unsigned s = 0; s < sizeof sizes / sizeof *sizes; s++) {
                memset(&r, 0, sizeof r);
                r.nodelay = cases[c].nodelay;
                r.ack_after_ms = cases[c].ack_after_ms;
                r.split = cases[c].split;
                r.slow_us = cases[c].slow_us;
                r.quickack = quickack;
                r.size = sizes[s];
                r.frames = frames;
                measure(&r);
            }
        }
    }
    return 0;
}
