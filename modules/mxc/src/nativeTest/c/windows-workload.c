#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <process.h>
#include <wchar.h>

enum { PERF_BLOCK = 16384, MAX_PERF_BYTES = 64 * 1024 * 1024 };

struct emitter {
    HANDLE pipe;
    DWORD bytes;
};

/** Writes a complete byte buffer to an inherited Windows pipe. */
static BOOL write_all(HANDLE stream, const void *buffer, DWORD size) {
    const char *next = buffer;
    while (size != 0) {
        DWORD written;
        if (!WriteFile(stream, next, size, &written, NULL) || written == 0) {
            return FALSE;
        }
        next += written;
        size -= written;
    }
    return TRUE;
}

/** Copies arbitrary bytes until EOF, optionally mirroring them to a second pipe. */
static int copy(HANDLE input, HANDLE output, HANDLE mirror) {
    char buffer[4096];
    for (;;) {
        DWORD read;
        if (!ReadFile(input, buffer, sizeof(buffer), &read, NULL)) {
            return GetLastError() == ERROR_BROKEN_PIPE ? 0 : 8;
        }
        if (read == 0) {
            return 0;
        }
        if (!write_all(output, buffer, read) || (mirror && !write_all(mirror, buffer, read))) {
            return 9;
        }
    }
}

/** Reads the bounded decimal byte count used by the performance fixture. */
static BOOL performance_size(const wchar_t *text, DWORD *bytes) {
    if (!*text) return FALSE;
    DWORD count = 0;
    for (const wchar_t *cursor = text; *cursor; ++cursor) {
        if (*cursor < L'0' || *cursor > L'9' || count > MAX_PERF_BYTES / 10) return FALSE;
        count = count * 10 + (DWORD)(*cursor - L'0');
    }
    if (count > MAX_PERF_BYTES) return FALSE;
    *bytes = count;
    return TRUE;
}

/** Emits the deterministic repeating byte sequence in bounded chunks. */
static unsigned __stdcall emit_pattern(void *context) {
    const struct emitter *output = context;
    unsigned char buffer[PERF_BLOCK];
    for (size_t index = 0; index < sizeof(buffer); ++index) buffer[index] = (unsigned char)index;
    for (DWORD left = output->bytes; left > 0;) {
        DWORD count = left > PERF_BLOCK ? PERF_BLOCK : left;
        if (!write_all(output->pipe, buffer, count)) return 10;
        left -= count;
    }
    return 0;
}

/** Checks every byte of stdin through EOF, optionally answering before EOF. */
static int receive_pattern(HANDLE input, DWORD expected, HANDLE echo) {
    unsigned char buffer[PERF_BLOCK];
    DWORD offset = 0;
    for (;;) {
        DWORD count;
        if (!ReadFile(input, buffer, sizeof(buffer), &count, NULL)) {
            if (GetLastError() == ERROR_BROKEN_PIPE) break;
            return 11;
        }
        if (!count) break;
        if (count > expected - offset) return 12;
        for (DWORD index = 0; index < count; ++index) {
            if (buffer[index] != (unsigned char)(offset + index)) return 13;
        }
        offset += count;
        if (echo && !write_all(echo, buffer, count)) return 14;
    }
    return offset == expected ? 0 : 15;
}

/** Accepts exactly one benchmark start byte before emitting any output. */
static BOOL await_emit_start(HANDLE input) {
    unsigned char start;
    DWORD count;
    if (!ReadFile(input, &start, 1, &count, NULL) || count != 1 || start != 0) return FALSE;
    if (!ReadFile(input, &start, 1, &count, NULL)) return GetLastError() == ERROR_BROKEN_PIPE;
    return count == 0;
}

/** Writes selected streams independently and, for duplex workloads, verifies simultaneous input. */
static int emit_streams(HANDLE input, HANDLE output, HANDLE error, DWORD bytes, BOOL want_out, BOOL want_err, BOOL duplex) {
    struct emitter standard = {output, bytes};
    struct emitter diagnostic = {error, bytes};
    if (!duplex) {
        if (!await_emit_start(input)) return 16;
        if (!want_err) return (int)emit_pattern(&standard);
        if (!want_out) return (int)emit_pattern(&diagnostic);
    }
    HANDLE threads[2];
    threads[0] = (HANDLE)_beginthreadex(NULL, 0, emit_pattern, &standard, 0, NULL);
    if (!threads[0]) return 17;
    threads[1] = (HANDLE)_beginthreadex(NULL, 0, emit_pattern, &diagnostic, 0, NULL);
    if (!threads[1]) ExitProcess(18);
    int code = duplex ? receive_pattern(input, bytes, NULL) : 0;
    if (WaitForMultipleObjects(2, threads, TRUE, 60000) != WAIT_OBJECT_0) ExitProcess(19);
    for (size_t index = 0; index < 2; ++index) {
        DWORD result;
        if (!GetExitCodeThread(threads[index], &result)) code = 20;
        else if (result != 0 && code == 0) code = (int)result;
        CloseHandle(threads[index]);
    }
    return code;
}

/** Runs an explicit performance workload without changing the legacy parity scenarios. */
static int performance_workload(int argc, wchar_t **argv, HANDLE input, HANDLE output, HANDLE error) {
    const wchar_t *mode = argv[1];
    if (wcscmp(mode, L"empty") == 0 || wcscmp(mode, L"retention") == 0) return argc == 2 ? 0 : 2;
    DWORD bytes;
    if (argc < 3 || !performance_size(argv[2], &bytes)) return 2;
    if (wcscmp(mode, L"emit") == 0 && argc == 4) {
        BOOL out = wcscmp(argv[3], L"stdout") == 0;
        BOOL err = wcscmp(argv[3], L"stderr") == 0;
        BOOL both = wcscmp(argv[3], L"both") == 0;
        return out || err || both ? emit_streams(input, output, error, bytes, out || both, err || both, FALSE) : 2;
    }
    if (argc != 3) return 2;
    if (wcscmp(mode, L"duplex") == 0) return emit_streams(input, output, error, bytes, TRUE, TRUE, TRUE);
    if (wcscmp(mode, L"ping") == 0) return receive_pattern(input, bytes, output);
    if (wcscmp(mode, L"ping-buffered") == 0) {
        int result = receive_pattern(input, bytes, NULL);
        struct emitter reply = {output, bytes};
        return result == 0 ? (int)emit_pattern(&reply) : result;
    }
    return 2;
}

/** Selects an observation and preserves Unicode command-line fixture paths. */
int wmain(int argc, wchar_t **argv) {
    if (argc < 2) {
        return 1;
    }
    HANDLE input = GetStdHandle(STD_INPUT_HANDLE);
    HANDLE output = GetStdHandle(STD_OUTPUT_HANDLE);
    HANDLE error = GetStdHandle(STD_ERROR_HANDLE);
    if (wcscmp(argv[1], L"separate") == 0) {
        return write_all(output, "out\r\n", 5) && write_all(error, "err\r\n", 5) ? 7 : 10;
    }
    if (wcscmp(argv[1], L"binary") == 0) {
        return copy(input, output, NULL);
    }
    if (wcscmp(argv[1], L"dual") == 0) {
        return copy(input, output, error);
    }
    if (wcscmp(argv[1], L"sleep") == 0) {
        Sleep(10000);
        return 0;
    }
    if (wcscmp(argv[1], L"read") == 0 && argc == 3) {
        HANDLE file = CreateFileW(argv[2], GENERIC_READ, FILE_SHARE_READ, NULL, OPEN_EXISTING, 0, NULL);
        if (file == INVALID_HANDLE_VALUE) {
            DWORD code = GetLastError();
            write_all(error, "open failed\r\n", 13);
            return code == ERROR_ACCESS_DENIED ? 5 : 11;
        }
        int status = copy(file, output, NULL);
        CloseHandle(file);
        return status;
    }
    return performance_workload(argc, argv, input, output, error);
}
