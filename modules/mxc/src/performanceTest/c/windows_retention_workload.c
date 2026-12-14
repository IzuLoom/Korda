#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <wchar.h>

enum { CHILD_WAIT_MS = 45000, BLOCKED_BYTES = 16 * 1024 * 1024 };

/** Writes every byte to an inherited pipe, including partial writes. */
static BOOL write_all(HANDLE stream, const void *data, DWORD size) {
    const char *next = data;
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

/** Saturates stderr while stdout stays open and empty. */
static int blocked_output(void) {
    HANDLE stream = GetStdHandle(STD_ERROR_HANDLE);
    char bytes[4096] = {0};
    for (size_t offset = 0; offset < BLOCKED_BYTES; offset += sizeof(bytes)) {
        if (!write_all(stream, bytes, sizeof(bytes))) {
            return EXIT_FAILURE;
        }
    }
    return EXIT_FAILURE;
}

/** Signals its own identity while retaining the inherited output pipe. */
static int descendant(void) {
    char marker[64];
    int size = snprintf(marker, sizeof(marker), "%lu\n", GetCurrentProcessId());
    if (size <= 0 || !write_all(GetStdHandle(STD_OUTPUT_HANDLE), marker, (DWORD) size)) {
        return EXIT_FAILURE;
    }
    Sleep(CHILD_WAIT_MS);
    return EXIT_FAILURE;
}

/** Launches the endpoint holder, then drops the direct child's copies of its outputs. */
static int spawn_descendant(const wchar_t *executable) {
    wchar_t command[32768];
    if (swprintf(command, _countof(command), L"\"%ls\" descendant", executable) < 0) {
        return EXIT_FAILURE;
    }
    STARTUPINFOW startup = { .cb = sizeof(startup), .dwFlags = STARTF_USESTDHANDLES };
    startup.hStdInput = GetStdHandle(STD_INPUT_HANDLE);
    startup.hStdOutput = GetStdHandle(STD_OUTPUT_HANDLE);
    startup.hStdError = GetStdHandle(STD_ERROR_HANDLE);
    PROCESS_INFORMATION child;
    if (!CreateProcessW(executable, command, NULL, NULL, TRUE, 0, NULL, NULL, &startup, &child)) {
        fprintf(stderr, "Cannot create descendant: %lu\n", GetLastError());
        return EXIT_FAILURE;
    }
    CloseHandle(startup.hStdOutput);
    CloseHandle(startup.hStdError);
    CloseHandle(child.hThread);
    WaitForSingleObject(child.hProcess, CHILD_WAIT_MS);
    CloseHandle(child.hProcess);
    return EXIT_FAILURE;
}

/** Supplies handle counts for one external launcher without reopening it per sample. */
static int resources(const wchar_t *pid_text) {
    wchar_t *end;
    unsigned long pid = wcstoul(pid_text, &end, 10);
    if (pid == 0 || *end != L'\0') {
        return EXIT_FAILURE;
    }
    HANDLE process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!process) {
        return EXIT_FAILURE;
    }
    int result = EXIT_SUCCESS;
    int command;
    while ((command = getchar()) != EOF) {
        DWORD handles;
        if (command != 'H' || !GetProcessHandleCount(process, &handles)
                || handles == 0 || printf("%lu\n", handles) < 0 || fflush(stdout) != 0) {
            result = EXIT_FAILURE;
            break;
        }
    }
    CloseHandle(process);
    return result;
}

/** Selects a deterministic blocked workload or a launcher handle-count observer. */
int wmain(int argc, wchar_t **argv) {
    if (argc == 3 && wcscmp(argv[1], L"resources") == 0) {
        return resources(argv[2]);
    }
    if (argc != 2) return EXIT_FAILURE;
    if (wcscmp(argv[1], L"blocked-input") == 0) {
        Sleep(CHILD_WAIT_MS);
        return EXIT_FAILURE;
    }
    if (wcscmp(argv[1], L"blocked-output") == 0) {
        return blocked_output();
    }
    if (wcscmp(argv[1], L"spawn-descendant") == 0) {
        return spawn_descendant(argv[0]);
    }
    if (wcscmp(argv[1], L"descendant") == 0) {
        return descendant();
    }
    return EXIT_FAILURE;
}
