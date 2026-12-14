#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <wchar.h>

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
    return 2;
}
