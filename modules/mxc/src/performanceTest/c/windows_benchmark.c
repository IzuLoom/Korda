#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#include "mxc.h"

#include <inttypes.h>
#include <limits.h>
#include <process.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

enum {
    MAX_WIDTH = MAXIMUM_WAIT_OBJECTS,
    MAX_INPUT = 16 * 1024 * 1024,
    MAX_OUTPUT = 64 * 1024 * 1024,
    MAX_REQUEST = 65536,
    IO_BLOCK = 16384,
    PING_BLOCK = 4096,
    FIRST_REPLY_MS = 5000,
    WAVE_TIMEOUT_MS = 90000,
    DRAIN_TIMEOUT_MS = 10000
};

enum workload { EMPTY, EMIT, PING, DUPLEX, RETENTION, BUFFERED_CONTROL, PING_BUFFERED };

struct spec {
    enum workload kind;
    size_t input_bytes;
    size_t output_bytes;
    size_t error_bytes;
};

static unsigned char pattern[IO_BLOCK + UINT8_MAX];

struct abi {
    int32_t (*spawn)(const char *, int32_t, MxcSandbox **, MxcErrorDetail *);
    int32_t (*take_stdio)(MxcSandbox *, MxcNativeStdio *);
    int32_t (*try_wait)(MxcSandbox *, int32_t *, int32_t *, int32_t *);
    int32_t (*wait)(MxcSandbox *, int32_t *, int32_t *);
    int32_t (*kill)(MxcSandbox *);
    void (*free_sandbox)(MxcSandbox *);
    void (*free_detail)(MxcErrorDetail *);
    void (*close_pipe)(ptrdiff_t);
};

struct wave {
    const struct abi *abi;
    const char *request;
    const struct spec *spec;
    LONGLONG frequency;
    HANDLE start;
    HANDLE admitted;
    HANDLE readers_ready;
    HANDLE failure;
    volatile LONG remaining_admissions;
    volatile LONG remaining_readers;
    bool setup_failed;
};

struct exchange {
    HANDLE update;
    volatile LONG received;
    volatile LONG ended;
};

struct transfer {
    struct wave *wave;
    struct exchange *exchange;
    ptrdiff_t pipe;
    size_t expected;
    size_t received;
    const char *stream;
};

/** Converts bounded benchmark intervals into nanoseconds using the monotonic Win32 clock. */
static uint64_t elapsed_nanos(LARGE_INTEGER begin, LARGE_INTEGER end, LONGLONG frequency) {
    return end.QuadPart > begin.QuadPart ?
        (uint64_t)((double)(end.QuadPart - begin.QuadPart) * 1000000000.0 / (double)frequency) : 0;
}

/** Loads each required C ABI function from the candidate's already opened DLL. */
static bool load_abi(HMODULE dll, struct abi *api) {
#define RESOLVE(member, symbol) do { \
        FARPROC address = GetProcAddress(dll, #symbol); \
        if (!address) { \
            fprintf(stderr, "Missing %s in the Windows benchmark DLL\n", #symbol); \
            return false; \
        } \
        _Static_assert(sizeof(api->member) == sizeof(address), "Windows function pointer size"); \
        memcpy(&api->member, &address, sizeof(address)); \
    } while (0)
    RESOLVE(spawn, mxc_spawn_json);
    RESOLVE(take_stdio, mxc_sandbox_take_native_stdio);
    RESOLVE(try_wait, mxc_sandbox_try_wait);
    RESOLVE(wait, mxc_sandbox_wait);
    RESOLVE(kill, mxc_sandbox_kill);
    RESOLVE(free_sandbox, mxc_sandbox_free);
    RESOLVE(free_detail, mxc_error_detail_free);
    RESOLVE(close_pipe, mxc_native_pipe_close);
#undef RESOLVE
    return true;
}

/** Reads one bounded, NUL-free UTF-8 request without altering its bytes. */
static bool read_request(const wchar_t *path, char *request) {
    FILE *file;
    if (_wfopen_s(&file, path, L"rb") != 0) return false;
    size_t size = fread(request, 1, MAX_REQUEST, file);
    bool valid = !ferror(file) && feof(file) && size > 0 && size < MAX_REQUEST &&
        memchr(request, '\0', size) == NULL &&
        MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, request, (int)size, NULL, 0) > 0;
    if (fclose(file) != 0 || !valid) return false;
    request[size] = '\0';
    return true;
}

/** Parses a nonnegative decimal argument with an explicit finite bound. */
static bool parse_count(const wchar_t *text, unsigned long maximum, unsigned long *count) {
    if (!*text) return false;
    unsigned long total = 0;
    for (; *text; ++text) {
        if (*text < L'0' || *text > L'9' || total > ULONG_MAX / 10) return false;
        unsigned long digit = (unsigned long)(*text - L'0');
        total *= 10;
        if (digit > ULONG_MAX - total) return false;
        total += digit;
    }
    if (total > maximum) return false;
    *count = total;
    return true;
}

/** Selects the expected wire lengths from the workload and output mode. */
static bool workload_spec(const wchar_t *kind, const wchar_t *stream, size_t size, struct spec *spec) {
    if (wcscmp(kind, L"empty") == 0) spec->kind = EMPTY;
    else if (wcscmp(kind, L"emit") == 0) spec->kind = EMIT;
    else if (wcscmp(kind, L"ping") == 0) spec->kind = PING;
    else if (wcscmp(kind, L"duplex") == 0) spec->kind = DUPLEX;
    else if (wcscmp(kind, L"retention") == 0) spec->kind = RETENTION;
    else if (wcscmp(kind, L"buffered-control") == 0) spec->kind = BUFFERED_CONTROL;
    else if (wcscmp(kind, L"ping-buffered") == 0) spec->kind = PING_BUFFERED;
    else return false;
    bool out = wcscmp(stream, L"stdout") == 0;
    bool err = wcscmp(stream, L"stderr") == 0;
    bool both = wcscmp(stream, L"both") == 0;
    if (spec->kind == EMPTY || spec->kind == RETENTION) return size == 0 && out;
    if (spec->kind == EMIT) {
        spec->output_bytes = out || both ? size : 0;
        spec->error_bytes = err || both ? size : 0;
        return out || err || both;
    }
    if (size == 0 || size > MAX_INPUT || (spec->kind == DUPLEX ? !both : !out)) return false;
    if (spec->kind == PING_BUFFERED && size < PING_BLOCK) return false;
    spec->input_bytes = size;
    spec->output_bytes = size;
    spec->error_bytes = spec->kind == DUPLEX ? size : 0;
    return true;
}

/** Completes one bounded Win32 pipe write, including any partial writes. */
static bool write_bytes(HANDLE pipe, const unsigned char *first, DWORD count) {
    for (DWORD offset = 0; offset < count;) {
        DWORD written = 0;
        BOOL succeeded = WriteFile(pipe, first + offset, count - offset, &written, NULL);
        if (!succeeded || written == 0 || written > count - offset) {
            fprintf(stderr, "WriteFile for benchmark stdin failed with Win32 error %lu\n",
                succeeded ? 0UL : GetLastError());
            return false;
        }
        offset += written;
    }
    return true;
}

/** Keeps a stuck Win32 call from outliving the benchmark with dangling stack pointers. */
static void abort_wait(const char *operation, DWORD status) {
    fprintf(stderr, "%s did not complete, wait status %lu, Win32 error %lu\n",
        operation, status, status == WAIT_FAILED ? GetLastError() : 0UL);
    fflush(stderr);
    TerminateProcess(GetCurrentProcess(), EXIT_FAILURE);
    abort();
}

/** Signals a benchmark event, failing immediately if Win32 rejects its handle. */
static void signal_event(HANDLE event, const char *operation) {
    if (!SetEvent(event)) abort_wait(operation, WAIT_FAILED);
}

/** Waits for a wave stage or an owning worker to fail before releasing it. */
static bool await_stage(const struct wave *wave, HANDLE stage, const char *operation) {
    HANDLE events[] = {wave->failure, stage};
    DWORD status = WaitForMultipleObjects(2, events, FALSE, WAVE_TIMEOUT_MS);
    if (status == WAIT_OBJECT_0) return false;
    if (status != WAIT_OBJECT_0 + 1) abort_wait(operation, status);
    return true;
}

/** Waits for one interactive transfer to be verified before sending another chunk. */
static bool await_reply(const struct transfer *transfer, size_t sent, LARGE_INTEGER delivery) {
    struct exchange *exchange = transfer->exchange;
    bool first_exchange = sent <= PING_BLOCK;
    while ((size_t)InterlockedCompareExchange(&exchange->received, 0, 0) < sent) {
        if (InterlockedCompareExchange(&exchange->ended, 0, 0)) return false;
        DWORD wait = WAVE_TIMEOUT_MS;
        if (first_exchange) {
            LARGE_INTEGER now;
            if (!QueryPerformanceCounter(&now)) return false;
            uint64_t duration = elapsed_nanos(delivery, now, transfer->wave->frequency);
            uint64_t limit = UINT64_C(1000000) * FIRST_REPLY_MS;
            if (duration >= limit) {
                LONG received = InterlockedCompareExchange(&exchange->received, 0, 0);
                if (sent == PING_BLOCK && received == 0) {
                    fprintf(stderr, "PING_REPLY_REQUIRED_BEFORE_EOF delivered=%zu replyBytes=0 afterDelivery=%" PRIu64 "ns\n",
                        sent, duration);
                } else {
                    fprintf(stderr, "Incomplete ProcessContainer ping reply after delivering %zu bytes\n", sent);
                }
                return false;
            }
            wait = (DWORD)((limit - duration + 999999) / 1000000);
        }
        DWORD status = WaitForSingleObject(exchange->update, wait);
        if (status != WAIT_OBJECT_0 && !(first_exchange && status == WAIT_TIMEOUT)) {
            fprintf(stderr, "Interactive reply wait failed with status %lu\n", status);
            return false;
        }
    }
    return true;
}

/** Releases all admitted workloads together, then writes input and signals EOF. */
static unsigned __stdcall write_input(void *context) {
    const struct transfer *transfer = context;
    HANDLE pipe = (HANDLE)transfer->pipe;
    bool ok = await_stage(transfer->wave, transfer->wave->readers_ready, "Benchmark reader readiness");
    if (ok && transfer->wave->spec->kind == EMIT) ok = write_bytes(pipe, pattern, 1);
    for (size_t offset = 0; ok && offset < transfer->expected;) {
        size_t remaining = transfer->expected - offset;
        DWORD step = transfer->exchange ? PING_BLOCK : IO_BLOCK;
        DWORD count = remaining > step ? step : (DWORD)remaining;
        ok = write_bytes(pipe, pattern + (offset & UINT8_MAX), count);
        offset += count;
        if (ok && transfer->exchange) {
            LARGE_INTEGER delivery;
            ok = QueryPerformanceCounter(&delivery) && await_reply(transfer, offset, delivery);
        }
    }
    transfer->wave->abi->close_pipe(transfer->pipe);
    return ok ? EXIT_SUCCESS : EXIT_FAILURE;
}

/** Drains one stream to EOF and checks each byte against the deterministic pattern. */
static unsigned __stdcall read_output(void *context) {
    struct transfer *transfer = context;
    HANDLE pipe = (HANDLE)transfer->pipe;
    unsigned char buffer[IO_BLOCK];
    size_t offset = 0;
    bool valid = true;
    if (InterlockedDecrement(&transfer->wave->remaining_readers) == 0) {
        signal_event(transfer->wave->readers_ready, "Benchmark reader signal");
    }
    for (;;) {
        DWORD count;
        if (!ReadFile(pipe, buffer, sizeof(buffer), &count, NULL)) {
            DWORD error = GetLastError();
            if (error == ERROR_BROKEN_PIPE) break;
            fprintf(stderr, "ReadFile for benchmark %s failed with Win32 error %lu\n", transfer->stream, error);
            valid = false;
            break;
        }
        if (count == 0) break;
        if (count > transfer->expected - offset || memcmp(buffer, pattern + (offset & UINT8_MAX), count) != 0) {
            fprintf(stderr, "Unexpected %s bytes at offset %zu with %lu bytes read and %zu expected in total\n",
                transfer->stream, offset, count, transfer->expected);
            valid = false;
            break;
        }
        offset += count;
        if (transfer->exchange) {
            InterlockedExchange(&transfer->exchange->received, (LONG)offset);
            signal_event(transfer->exchange->update, "Benchmark reply signal");
        }
    }
    transfer->wave->abi->close_pipe(transfer->pipe);
    if (transfer->exchange) {
        InterlockedExchange(&transfer->exchange->ended, 1);
        signal_event(transfer->exchange->update, "Benchmark reply close signal");
    }
    if (!valid) return EXIT_FAILURE;
    if (offset != transfer->expected) {
        fprintf(stderr, "Short benchmark %s, received %zu of %zu bytes\n", transfer->stream, offset, transfer->expected);
        return EXIT_FAILURE;
    }
    transfer->received = offset;
    return EXIT_SUCCESS;
}

/** Collects a bounded group of completed threads and releases their Win32 handles. */
static bool join_threads(const HANDLE *threads, DWORD count, DWORD timeout, const char *operation) {
    if (count == 0) return true;
    DWORD status = WaitForMultipleObjects(count, threads, TRUE, timeout);
    if (status != WAIT_OBJECT_0) abort_wait(operation, status);
    bool succeeded = true;
    for (DWORD index = 0; index < count; ++index) {
        DWORD code;
        if (!GetExitCodeThread(threads[index], &code) || code != EXIT_SUCCESS) succeeded = false;
        CloseHandle(threads[index]);
    }
    return succeeded;
}

/** Gives the started I/O thread sole ownership of one transferred pipe. */
static bool start_transfer(struct transfer *transfer, ptrdiff_t *pipe,
        unsigned (__stdcall *operation)(void *), HANDLE *threads, DWORD *started) {
    transfer->pipe = *pipe;
    uintptr_t thread = _beginthreadex(NULL, 0, operation, transfer, 0, NULL);
    if (!thread) {
        fprintf(stderr, "Cannot start the benchmark %s thread\n", transfer->stream);
        return false;
    }
    threads[(*started)++] = (HANDLE)thread;
    *pipe = 0;
    return true;
}

/** Transfers stdout, stderr and stdin while the native wait enforces the child deadline. */
static bool check_child(struct wave *wave, MxcSandbox *child) {
    const struct abi *api = wave->abi;
    MxcNativeStdio stdio = {0};
    bool interactive = wave->spec->kind == PING || wave->spec->kind == PING_BUFFERED;
    struct exchange exchange = {interactive ? CreateEventW(NULL, FALSE, FALSE, NULL) : NULL, 0, 0};
    struct exchange *reply = interactive ? &exchange : NULL;
    struct transfer output = {wave, reply, 0, wave->spec->output_bytes, 0, "stdout"};
    struct transfer error = {wave, NULL, 0, wave->spec->error_bytes, 0, "stderr"};
    struct transfer input = {wave, reply, 0, wave->spec->input_bytes, 0, "stdin"};
    HANDLE threads[3];
    DWORD started = 0;
    int32_t status = api->take_stdio(child, &stdio);
    bool ok = status == MXC_STATUS_SUCCESS && stdio.stdout_handle && stdio.stderr_handle && stdio.stdin_handle;
    if (!ok) {
        fprintf(stderr, "mxc_sandbox_take_native_stdio did not transfer three pipes, status %" PRId32 "\n", status);
    }
    if (interactive && !exchange.update) {
        fprintf(stderr, "Cannot initialize interactive benchmark reply event\n");
        ok = false;
    }
    if (ok) {
        ok = start_transfer(&output, &stdio.stdout_handle, read_output, threads, &started) &&
            start_transfer(&error, &stdio.stderr_handle, read_output, threads, &started) &&
            start_transfer(&input, &stdio.stdin_handle, write_input, threads, &started);
    }
    api->close_pipe(stdio.stdin_handle);
    api->close_pipe(stdio.stdout_handle);
    api->close_pipe(stdio.stderr_handle);

    if (ok) {
        int32_t exit_code = -1;
        int32_t timed_out = -1;
        status = api->wait(child, &exit_code, &timed_out);
        ok = status == MXC_STATUS_SUCCESS && exit_code == 0 && timed_out == 0;
        if (!ok) {
            fprintf(stderr, "mxc_sandbox_wait status %" PRId32 ", exit %" PRId32 ", timeout %" PRId32 "\n",
                status, exit_code, timed_out);
        }
    }
    if (!ok) {
        signal_event(wave->failure, "Benchmark worker failure");
        api->kill(child);
    }
    bool drained = join_threads(threads, started, DRAIN_TIMEOUT_MS, "Benchmark pipe drain");
    if (exchange.update) CloseHandle(exchange.update);
    return ok && drained && output.received == wave->spec->output_bytes && error.received == wave->spec->error_bytes;
}

/** Launches a child and keeps its stdin open until every worker confirms admission. */
static unsigned __stdcall run_child(void *context) {
    struct wave *wave = context;
    DWORD status = WaitForSingleObject(wave->start, WAVE_TIMEOUT_MS);
    if (status != WAIT_OBJECT_0) abort_wait("Benchmark start", status);
    if (wave->setup_failed) return EXIT_FAILURE;

    MxcSandbox *child = NULL;
    MxcErrorDetail detail = {0};
    int32_t result = wave->abi->spawn(wave->request, 0, &child, &detail);
    bool launched = result == MXC_STATUS_SUCCESS && child != NULL;
    if (!launched) {
        fprintf(stderr, "mxc_spawn_json returned %" PRId32 "%s%s\n",
            result, detail.message_utf8 ? ", " : "", detail.message_utf8 ? detail.message_utf8 : "");
    }
    wave->abi->free_detail(&detail);
    if (!launched) {
        signal_event(wave->failure, "Benchmark admission failure");
        wave->abi->free_sandbox(child);
        return EXIT_FAILURE;
    }
    if (wave->spec->kind == EMIT) {
        int32_t exit_code, running, timed_out;
        if (wave->abi->try_wait(child, &exit_code, &running, &timed_out) != MXC_STATUS_SUCCESS || running != 1) {
            fputs("The ProcessContainer emitter ended before the reader barrier\n", stderr);
            signal_event(wave->failure, "Benchmark admission failure");
            wave->abi->free_sandbox(child);
            return EXIT_FAILURE;
        }
    }
    if (InterlockedDecrement(&wave->remaining_admissions) == 0) {
        signal_event(wave->admitted, "Benchmark admission signal");
    }
    if (!await_stage(wave, wave->admitted, "Benchmark admission")) {
        wave->abi->free_sandbox(child);
        return EXIT_FAILURE;
    }
    bool ok = check_child(wave, child);
    wave->abi->free_sandbox(child);
    return ok ? EXIT_SUCCESS : EXIT_FAILURE;
}

/** Measures one complete concurrent wave from release of prepared workers through native cleanup. */
static bool measure_wave(struct wave *wave, DWORD width, uint64_t *elapsed) {
    wave->start = CreateEventW(NULL, TRUE, FALSE, NULL);
    wave->admitted = CreateEventW(NULL, TRUE, FALSE, NULL);
    wave->readers_ready = CreateEventW(NULL, TRUE, FALSE, NULL);
    wave->failure = CreateEventW(NULL, TRUE, FALSE, NULL);
    wave->remaining_admissions = (LONG)width;
    wave->remaining_readers = 2 * (LONG)width;
    wave->setup_failed = false;
    HANDLE workers[MAX_WIDTH];
    DWORD started = 0;
    LARGE_INTEGER begin = {0};
    LARGE_INTEGER end = {0};
    bool ok = wave->start && wave->admitted && wave->readers_ready && wave->failure;
    if (ok) {
        for (; started < width; ++started) {
            uintptr_t thread = _beginthreadex(NULL, 0, run_child, wave, 0, NULL);
            if (!thread) break;
            workers[started] = (HANDLE)thread;
        }
        wave->setup_failed = started != width || !QueryPerformanceCounter(&begin);
        signal_event(wave->start, "Benchmark start signal");
        ok = join_threads(workers, started, WAVE_TIMEOUT_MS, "Benchmark wave") && !wave->setup_failed &&
            QueryPerformanceCounter(&end) && end.QuadPart > begin.QuadPart;
    }
    if (wave->admitted) CloseHandle(wave->admitted);
    if (wave->start) CloseHandle(wave->start);
    if (wave->readers_ready) CloseHandle(wave->readers_ready);
    if (wave->failure) CloseHandle(wave->failure);
    if (!ok) return false;
    *elapsed = elapsed_nanos(begin, end, wave->frequency);
    return *elapsed > 0;
}

/** Verifies native admission refusal for the same ProcessContainer request used in the benchmark. */
static bool check_unavailable(const struct abi *api, const char *request) {
    MxcSandbox *child = NULL;
    MxcErrorDetail detail = {0};
    int32_t status = api->spawn(request, 0, &child, &detail);
    bool has_reason = detail.message_utf8 && detail.message_utf8[strspn(detail.message_utf8, " \r\n\t")];
    bool refused = status == MXC_STATUS_BACKEND_UNAVAILABLE && child == NULL && has_reason;
    if (!refused) {
        fprintf(stderr, "Expected ProcessContainer admission refusal, status %" PRId32 "%s%s\n",
            status, has_reason ? ", " : "", has_reason ? detail.message_utf8 : "");
    }
    api->free_detail(&detail);
    api->free_sandbox(child);
    return refused && puts("BACKEND_UNAVAILABLE") >= 0 && fflush(stdout) == 0;
}

/** Pauses between timed retention waves until the monitor records the quiescent process. */
static bool retention_checkpoint(const wchar_t *directory, unsigned long count) {
    size_t capacity = wcslen(directory) + 40;
    wchar_t *path = malloc(capacity * sizeof(*path));
    if (!path) return false;
    bool ok = false;
    if (swprintf_s(path, capacity, L"%ls\\%lu.ready", directory, count) >= 0) {
        HANDLE marker = CreateFileW(path, GENERIC_WRITE, FILE_SHARE_READ, NULL, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, NULL);
        if (marker != INVALID_HANDLE_VALUE && CloseHandle(marker) &&
                swprintf_s(path, capacity, L"%ls\\%lu.ack", directory, count) >= 0) {
            ULONGLONG start = GetTickCount64();
            do {
                DWORD attributes = GetFileAttributesW(path);
                if (attributes != INVALID_FILE_ATTRIBUTES) {
                    ok = (attributes & FILE_ATTRIBUTE_DIRECTORY) == 0;
                    break;
                }
                DWORD error = GetLastError();
                if (error != ERROR_FILE_NOT_FOUND) break;
                Sleep(5);
            } while (GetTickCount64() - start < 10000);
        }
    }
    free(path);
    if (!ok) fprintf(stderr, "Retention monitor did not acknowledge checkpoint %lu\n", count);
    return ok;
}

/** Loads the candidate DLL and emits a record only for a byte-perfect successful wave. */
int wmain(int argc, wchar_t **argv) {
    bool unavailable = argc == 4 && wcscmp(argv[3], L"unavailable") == 0;
    unsigned long bytes = 0, width = 0, warmups = 0, iterations = 0;
    struct spec spec = {0};
    if (!unavailable && (argc != 9 || !parse_count(argv[4], MAX_OUTPUT, &bytes) ||
            !workload_spec(argv[3], argv[5], bytes, &spec) ||
            !parse_count(argv[6], MAX_WIDTH, &width) || width == 0 ||
            !parse_count(argv[7], 100000, &warmups) || !parse_count(argv[8], 100000, &iterations) ||
            iterations == 0 || (spec.kind == PING_BUFFERED && (width != 1 || warmups != 0 || iterations != 1)))) {
        fputs("Usage: windows_benchmark <DLL> <request.json> <kind> <bytes> <stream> <width> <warmups> <iterations>\n"
            "       windows_benchmark <DLL> <request.json> unavailable\n", stderr);
        return EXIT_FAILURE;
    }
    char *request = malloc(MAX_REQUEST);
    LARGE_INTEGER frequency = {0};
    LARGE_INTEGER opened;
    if (!request || !read_request(argv[2], request) || !QueryPerformanceFrequency(&frequency) ||
            frequency.QuadPart <= 0 || !QueryPerformanceCounter(&opened)) {
        fputs("Cannot prepare the benchmark request or clock\n", stderr);
        free(request);
        return EXIT_FAILURE;
    }
    HMODULE dll = LoadLibraryExW(argv[1], NULL, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!dll) {
        fprintf(stderr, "Cannot load benchmark DLL, Win32 error %lu\n", GetLastError());
        free(request);
        return EXIT_FAILURE;
    }
    struct abi api;
    bool ok = load_abi(dll, &api);
    if (unavailable) {
        if (ok) ok = check_unavailable(&api, request);
        free(request);
        FreeLibrary(dll);
        return ok ? EXIT_SUCCESS : EXIT_FAILURE;
    }
    wchar_t cold[2];
    if (ok && GetEnvironmentVariableW(L"MXC_PERF_COLD_LAUNCH", cold, 2) == 1 && cold[0] == L'1') {
        LARGE_INTEGER now;
        uint64_t elapsed = QueryPerformanceCounter(&now) ? elapsed_nanos(opened, now, frequency.QuadPart) : 0;
        ok = elapsed > 0 && printf("OPEN %" PRIu64 "\n", elapsed) > 0 && fflush(stdout) == 0;
    }
    wchar_t *retention_dir = NULL;
    size_t retention_length = 0;
    if (_wdupenv_s(&retention_dir, &retention_length, L"MXC_PERF_RETENTION_DIR") != 0 ||
            (retention_dir && (spec.kind != RETENTION || iterations != 1000 || width != 1 || retention_length < 2))) {
        fputs("Invalid retention monitor directory or workload\n", stderr);
        ok = false;
    }
    if (ok) {
        for (size_t index = 0; index < sizeof(pattern); ++index) pattern[index] = (unsigned char)index;
        struct wave wave = {.abi = &api, .request = request, .spec = &spec, .frequency = frequency.QuadPart};
        for (unsigned long index = 0; index < warmups + iterations; ++index) {
            if (retention_dir && index == warmups && !retention_checkpoint(retention_dir, 0)) {
                ok = false;
                break;
            }
            uint64_t elapsed;
            ok = measure_wave(&wave, width, &elapsed);
            if (!ok) {
                fprintf(stderr, "Windows C ABI benchmark wave %lu failed\n", index + 1);
                break;
            }
            if (index < warmups) {
                puts("WARMUP");
            } else {
                printf("SAMPLE %" PRIu64 " %" PRIu64 " %" PRIu64 "\n",
                    elapsed, (uint64_t)spec.output_bytes * width, (uint64_t)spec.error_bytes * width);
            }
            if (fflush(stdout) != 0) {
                fputs("Cannot flush the Windows C ABI benchmark result\n", stderr);
                ok = false;
                break;
            }
            if (retention_dir && index >= warmups) {
                unsigned long measured = index - warmups + 1;
                if (measured % 200 == 0 && !retention_checkpoint(retention_dir, measured)) {
                    ok = false;
                    break;
                }
            }
        }
    }
    free(retention_dir);
    free(request);
    FreeLibrary(dll);
    return ok ? EXIT_SUCCESS : EXIT_FAILURE;
}
