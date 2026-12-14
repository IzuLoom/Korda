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
    MAX_REQUEST = 65536,
    IO_BLOCK = 16384,
    WAVE_TIMEOUT_MS = 90000,
    DRAIN_TIMEOUT_MS = 10000
};

struct abi {
    int32_t (*spawn)(const char *, int32_t, MxcSandbox **, MxcErrorDetail *);
    int32_t (*take_stdio)(MxcSandbox *, MxcNativeStdio *);
    int32_t (*wait)(MxcSandbox *, int32_t *, int32_t *);
    int32_t (*kill)(MxcSandbox *);
    void (*free_sandbox)(MxcSandbox *);
    void (*free_detail)(MxcErrorDetail *);
    void (*close_pipe)(ptrdiff_t);
};

struct wave {
    const struct abi *abi;
    const char *request;
    const uint8_t *input;
    size_t bytes;
    size_t error_bytes;
    HANDLE start;
    HANDLE admitted;
    volatile LONG remaining;
    bool setup_failed;
};

struct transfer {
    const struct abi *abi;
    const uint8_t *input;
    ptrdiff_t pipe;
    size_t expected;
    size_t received;
    const char *stream;
};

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

/** Distinguishes workloads that echo the same input onto stderr as well as stdout. */
static bool echoes_stderr(const wchar_t *path) {
    const wchar_t *name = path;
    for (const wchar_t *cursor = path; *cursor; ++cursor) {
        if (*cursor == L'\\' || *cursor == L'/') name = cursor + 1;
    }
    return wcsncmp(name, L"dual", 4) == 0;
}

/** Writes all input and closes its pipe to signal EOF. */
static unsigned __stdcall write_input(void *context) {
    const struct transfer *transfer = context;
    HANDLE pipe = (HANDLE)transfer->pipe;
    size_t offset = 0;
    while (offset < transfer->expected) {
        size_t remaining = transfer->expected - offset;
        DWORD count = (DWORD)(remaining > IO_BLOCK ? IO_BLOCK : remaining);
        DWORD written = 0;
        BOOL succeeded = WriteFile(pipe, transfer->input + offset, count, &written, NULL);
        if (!succeeded || written == 0 || written > count) {
            fprintf(stderr, "WriteFile for benchmark stdin failed at %zu with Win32 error %lu\n",
                offset, succeeded ? 0UL : GetLastError());
            break;
        }
        offset += written;
    }
    transfer->abi->close_pipe(transfer->pipe);
    return offset == transfer->expected ? EXIT_SUCCESS : EXIT_FAILURE;
}

/** Drains one stream to EOF and verifies its exact byte count and repeating sequence. */
static unsigned __stdcall read_output(void *context) {
    struct transfer *transfer = context;
    HANDLE pipe = (HANDLE)transfer->pipe;
    unsigned char buffer[IO_BLOCK];
    size_t offset = 0;
    bool valid = true;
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
        if (count > transfer->expected - offset || memcmp(buffer, transfer->input + offset, count) != 0) {
            fprintf(stderr, "Unexpected %s bytes at offset %zu with %lu bytes read and %zu expected in total\n",
                transfer->stream, offset, count, transfer->expected);
            valid = false;
            break;
        }
        offset += count;
    }
    transfer->abi->close_pipe(transfer->pipe);
    if (!valid) return EXIT_FAILURE;
    if (offset != transfer->expected) {
        fprintf(stderr, "Short benchmark %s, received %zu of %zu bytes\n", transfer->stream, offset, transfer->expected);
        return EXIT_FAILURE;
    }
    transfer->received = offset;
    return EXIT_SUCCESS;
}

/** Keeps a stuck Win32 call from outliving the benchmark with dangling stack pointers. */
static void abort_wait(const char *operation, DWORD status) {
    fprintf(stderr, "%s did not complete, wait status %lu, Win32 error %lu\n",
        operation, status, status == WAIT_FAILED ? GetLastError() : 0UL);
    fflush(stderr);
    TerminateProcess(GetCurrentProcess(), EXIT_FAILURE);
    abort();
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
static bool check_child(const struct wave *wave, MxcSandbox *child) {
    const struct abi *api = wave->abi;
    MxcNativeStdio stdio = {0};
    struct transfer output = {api, wave->input, 0, wave->bytes, 0, "stdout"};
    struct transfer error = {api, wave->input, 0, wave->error_bytes, 0, "stderr"};
    struct transfer input = {api, wave->input, 0, wave->bytes, 0, "stdin"};
    HANDLE threads[3];
    DWORD started = 0;
    int32_t status = api->take_stdio(child, &stdio);
    bool ok = status == MXC_STATUS_SUCCESS && stdio.stdout_handle && stdio.stderr_handle && stdio.stdin_handle;
    if (!ok) {
        fprintf(stderr, "mxc_sandbox_take_native_stdio did not transfer three pipes, status %" PRId32 "\n", status);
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
    if (!ok) api->kill(child);
    if (!join_threads(threads, started, DRAIN_TIMEOUT_MS, "Benchmark pipe drain")) return false;
    return ok && output.received == wave->bytes && error.received == wave->error_bytes;
}

/** Launches a child and keeps its stdin open until every worker has attempted admission. */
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
    if (InterlockedDecrement(&wave->remaining) == 0 && !SetEvent(wave->admitted)) {
        abort_wait("Benchmark admission signal", WAIT_FAILED);
    }
    if (!launched) {
        wave->abi->free_sandbox(child);
        return EXIT_FAILURE;
    }
    status = WaitForSingleObject(wave->admitted, WAVE_TIMEOUT_MS);
    if (status != WAIT_OBJECT_0) {
        wave->abi->free_sandbox(child);
        abort_wait("Benchmark admission", status);
    }
    bool ok = check_child(wave, child);
    wave->abi->free_sandbox(child);
    return ok ? EXIT_SUCCESS : EXIT_FAILURE;
}

/** Measures one complete concurrent wave from release of prepared workers through native cleanup. */
static bool measure_wave(struct wave *wave, DWORD width, LONGLONG frequency, uint64_t *elapsed) {
    wave->start = CreateEventW(NULL, TRUE, FALSE, NULL);
    wave->admitted = CreateEventW(NULL, TRUE, FALSE, NULL);
    wave->remaining = (LONG)width;
    wave->setup_failed = false;
    HANDLE workers[MAX_WIDTH];
    DWORD started = 0;
    LARGE_INTEGER begin = {0};
    LARGE_INTEGER end = {0};
    bool ok = wave->start && wave->admitted;
    if (ok) {
        for (; started < width; ++started) {
            uintptr_t thread = _beginthreadex(NULL, 0, run_child, wave, 0, NULL);
            if (!thread) break;
            workers[started] = (HANDLE)thread;
        }
        wave->setup_failed = started != width || !QueryPerformanceCounter(&begin);
        if (!SetEvent(wave->start)) abort_wait("Benchmark start signal", WAIT_FAILED);
        ok = join_threads(workers, started, WAVE_TIMEOUT_MS, "Benchmark wave") && !wave->setup_failed &&
            QueryPerformanceCounter(&end) && end.QuadPart > begin.QuadPart;
    }
    if (wave->admitted) CloseHandle(wave->admitted);
    if (wave->start) CloseHandle(wave->start);
    if (!ok) return false;
    *elapsed = (uint64_t)((double)(end.QuadPart - begin.QuadPart) * 1000000000.0 / (double)frequency);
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

/** Loads the candidate DLL and emits a record only for a byte-perfect successful wave. */
int wmain(int argc, wchar_t **argv) {
    bool unavailable = argc == 4 && wcscmp(argv[3], L"unavailable") == 0;
    unsigned long bytes = 0, width = 0, warmups = 0, iterations = 0;
    if (!unavailable && (argc != 7 || !parse_count(argv[3], MAX_INPUT, &bytes) || !parse_count(argv[4], MAX_WIDTH, &width) ||
            width == 0 || !parse_count(argv[5], 100000, &warmups) || !parse_count(argv[6], 100000, &iterations) ||
            iterations == 0)) {
        fputs("Usage: windows_benchmark <DLL> <request.json> <input bytes> <width> <warmups> <iterations>\n"
            "       windows_benchmark <DLL> <request.json> unavailable\n", stderr);
        return EXIT_FAILURE;
    }
    HMODULE dll = LoadLibraryExW(argv[1], NULL, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!dll) {
        fprintf(stderr, "Cannot load benchmark DLL, Win32 error %lu\n", GetLastError());
        return EXIT_FAILURE;
    }
    struct abi api;
    char *request = malloc(MAX_REQUEST);
    bool ok = request && read_request(argv[2], request) && load_abi(dll, &api);
    if (!ok) fputs("Cannot prepare the benchmark request\n", stderr);
    if (unavailable) {
        if (ok) ok = check_unavailable(&api, request);
        free(request);
        FreeLibrary(dll);
        return ok ? EXIT_SUCCESS : EXIT_FAILURE;
    }
    uint8_t *input = malloc(bytes ? bytes : 1);
    LARGE_INTEGER frequency = {0};
    if (!input || !QueryPerformanceFrequency(&frequency) || frequency.QuadPart <= 0) {
        fputs("Cannot prepare benchmark buffers or clock\n", stderr);
        ok = false;
    }
    if (ok) {
        for (unsigned long index = 0; index < bytes; ++index) input[index] = (uint8_t)(index & 255UL);
        size_t error_bytes = echoes_stderr(argv[2]) ? bytes : 0;
        struct wave wave = {&api, request, input, bytes, error_bytes, NULL, NULL, 0, false};
        for (unsigned long index = 0; index < warmups + iterations; ++index) {
            uint64_t elapsed;
            ok = measure_wave(&wave, width, frequency.QuadPart, &elapsed);
            if (!ok) {
                fprintf(stderr, "Windows C ABI benchmark wave %lu failed\n", index + 1);
                break;
            }
            if (index < warmups) {
                puts("WARMUP");
            } else {
                printf("SAMPLE %" PRIu64 " %" PRIu64 " %" PRIu64 "\n",
                    elapsed, (uint64_t)bytes * width, (uint64_t)error_bytes * width);
            }
            if (fflush(stdout) != 0) {
                fputs("Cannot flush the Windows C ABI benchmark result\n", stderr);
                ok = false;
                break;
            }
        }
    }
    free(input);
    free(request);
    FreeLibrary(dll);
    return ok ? EXIT_SUCCESS : EXIT_FAILURE;
}
