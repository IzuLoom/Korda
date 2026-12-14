#define WIN32_LEAN_AND_MEAN
#define _WIN32_WINNT 0x0A00
#include <windows.h>
#include <psapi.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <wchar.h>

enum { COMMAND_CAPACITY = 32767, SAMPLE_INTERVAL_MILLIS = 10, TIMEOUT_EXIT = 124 };

static const unsigned retention_waves[] = {0, 200, 400, 600, 800, 1000};

struct process_sample {
    DWORD handles;
    unsigned long long working_set;
    unsigned long long private_bytes;
};

struct retention {
    const wchar_t *directory;
    struct process_sample points[_countof(retention_waves)];
    size_t next;
};

struct samples {
    unsigned long long peak_working_set;
    DWORD peak_handles;
    unsigned long long count;
};

/** Appends repeated UTF-16 code units and reserves space for the final null. */
static BOOL append(wchar_t *command, size_t *length, wchar_t value, size_t count) {
    if (count >= COMMAND_CAPACITY - *length) {
        return FALSE;
    }
    while (count-- != 0) {
        command[(*length)++] = value;
    }
    return TRUE;
}

/** Preserves empty arguments, quotes and backslashes according to the Windows CRT argv rules. */
static BOOL append_argument(wchar_t *command, size_t *length, const wchar_t *argument) {
    if (!append(command, length, L'"', 1)) {
        return FALSE;
    }
    for (;;) {
        size_t slashes = 0;
        while (*argument == L'\\') {
            ++slashes;
            ++argument;
        }
        if (*argument == L'\0') {
            return append(command, length, L'\\', 2 * slashes) && append(command, length, L'"', 1);
        }
        size_t escaped = *argument == L'"' ? 2 * slashes + 1 : slashes;
        if (!append(command, length, L'\\', escaped) || !append(command, length, *argument++, 1)) {
            return FALSE;
        }
    }
}

/** Reports a failing system call without changing the child's standard output. */
static void report_error(const wchar_t *operation, DWORD error) {
    fwprintf(stderr, L"windows_monitor: %ls failed (%lu)\n", operation, error);
}

/** Makes a private inheritable copy of a standard handle or opens NUL if absent. */
static HANDLE standard_handle(DWORD stream, DWORD access) {
    HANDLE current = GetStdHandle(stream);
    HANDLE duplicate = NULL;
    if (current == NULL || current == INVALID_HANDLE_VALUE) {
        SECURITY_ATTRIBUTES attributes = {sizeof(attributes), NULL, TRUE};
        duplicate = CreateFileW(L"NUL", access, FILE_SHARE_READ | FILE_SHARE_WRITE, &attributes,
                                OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
        return duplicate == INVALID_HANDLE_VALUE ? NULL : duplicate;
    }
    HANDLE self = GetCurrentProcess();
    return DuplicateHandle(self, current, self, &duplicate, 0, TRUE, DUPLICATE_SAME_ACCESS) ? duplicate : NULL;
}

/** Creates the process suspended inside the cleanup job with only the three standard handles inherited. */
static BOOL spawn(const wchar_t *launcher, wchar_t *command, HANDLE job, PROCESS_INFORMATION *child,
                  LARGE_INTEGER *started) {
    const DWORD streams[] = {STD_INPUT_HANDLE, STD_OUTPUT_HANDLE, STD_ERROR_HANDLE};
    HANDLE handles[3] = {NULL, NULL, NULL};
    LPPROC_THREAD_ATTRIBUTE_LIST attributes = NULL;
    BOOL initialized = FALSE;
    BOOL created = FALSE;
    const wchar_t *operation = L"duplicate a standard handle";
    for (size_t index = 0; index < 3; ++index) {
        handles[index] = standard_handle(streams[index], index == 0 ? GENERIC_READ : GENERIC_WRITE);
        if (handles[index] == NULL) {
            goto cleanup;
        }
    }
    operation = L"InitializeProcThreadAttributeList";
    SIZE_T size = 0;
    InitializeProcThreadAttributeList(NULL, 2, 0, &size);
    if (size == 0) {
        goto cleanup;
    }
    attributes = HeapAlloc(GetProcessHeap(), 0, size);
    if (attributes == NULL) {
        SetLastError(ERROR_OUTOFMEMORY);
        goto cleanup;
    }
    initialized = InitializeProcThreadAttributeList(attributes, 2, 0, &size);
    if (!initialized) {
        goto cleanup;
    }
    operation = L"UpdateProcThreadAttribute";
    if (!UpdateProcThreadAttribute(attributes, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
                                   handles, sizeof(handles), NULL, NULL) ||
            !UpdateProcThreadAttribute(attributes, 0, PROC_THREAD_ATTRIBUTE_JOB_LIST, &job, sizeof(job), NULL, NULL)) {
        goto cleanup;
    }

    STARTUPINFOEXW startup = {0};
    startup.StartupInfo.cb = sizeof(startup);
    startup.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    startup.StartupInfo.hStdInput = handles[0];
    startup.StartupInfo.hStdOutput = handles[1];
    startup.StartupInfo.hStdError = handles[2];
    startup.lpAttributeList = attributes;
    operation = L"QueryPerformanceCounter";
    if (!QueryPerformanceCounter(started)) {
        goto cleanup;
    }
    operation = L"CreateProcessW";
    created = CreateProcessW(launcher, command, NULL, NULL, TRUE, CREATE_SUSPENDED | EXTENDED_STARTUPINFO_PRESENT,
                             NULL, NULL, &startup.StartupInfo, child);

cleanup:
    if (!created) {
        report_error(operation, GetLastError());
    }
    if (initialized) {
        DeleteProcThreadAttributeList(attributes);
    }
    if (attributes != NULL) {
        HeapFree(GetProcessHeap(), 0, attributes);
    }
    for (size_t index = 0; index < 3; ++index) {
        if (handles[index] != NULL) {
            CloseHandle(handles[index]);
        }
    }
    return created;
}

/** Creates a private job whose final handle closes every remaining descendant. */
static HANDLE cleanup_job(void) {
    HANDLE job = CreateJobObjectW(NULL, NULL);
    if (job == NULL) {
        report_error(L"CreateJobObjectW", GetLastError());
        return NULL;
    }
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits = {0};
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
    if (!SetInformationJobObject(job, JobObjectExtendedLimitInformation, &limits, sizeof(limits))) {
        report_error(L"SetInformationJobObject", GetLastError());
        CloseHandle(job);
        return NULL;
    }
    return job;
}

/** Reads the process counts of the monitor's own job, including its nested jobs. */
static BOOL job_accounting(HANDLE job, JOBOBJECT_BASIC_ACCOUNTING_INFORMATION *counts) {
    if (!QueryInformationJobObject(job, JobObjectBasicAccountingInformation, counts, sizeof(*counts), NULL)) {
        report_error(L"QueryInformationJobObject", GetLastError());
        return FALSE;
    }
    return TRUE;
}

/** Checks for outstanding descendants before closing the job, which would kill them. */
static BOOL verify_job_exit(HANDLE job, JOBOBJECT_BASIC_ACCOUNTING_INFORMATION *counts) {
    ULONGLONG deadline = GetTickCount64() + 250;
    do {
        if (!job_accounting(job, counts)) {
            return FALSE;
        }
        if (counts->ActiveProcesses == 0 && counts->TotalProcesses != 0) {
            return TRUE;
        }
        Sleep(SAMPLE_INTERVAL_MILLIS);
    } while (GetTickCount64() < deadline);
    fwprintf(stderr, L"windows_monitor: job did not empty after launcher exit (%lu active, %lu total)\n",
             counts->ActiveProcesses, counts->TotalProcesses);
    return FALSE;
}

/** Observes only the launcher and tolerates a failed sample if the process just exited. */
static BOOL observe(HANDLE process, struct samples *observed) {
    PROCESS_MEMORY_COUNTERS memory = {.cb = sizeof(memory)};
    DWORD handles;
    if (!GetProcessMemoryInfo(process, &memory, sizeof(memory)) || !GetProcessHandleCount(process, &handles)) {
        DWORD error = GetLastError();
        if (WaitForSingleObject(process, 0) == WAIT_OBJECT_0) {
            return TRUE;
        }
        report_error(L"sample launcher resources", error);
        return FALSE;
    }
    if (memory.PeakWorkingSetSize > observed->peak_working_set) {
        observed->peak_working_set = (unsigned long long) memory.PeakWorkingSetSize;
    }
    if (handles > observed->peak_handles) {
        observed->peak_handles = handles;
    }
    ++observed->count;
    return TRUE;
}

/** Creates a checkpoint path under the caller's isolated, pre-created handshake directory. */
static BOOL checkpoint_path(wchar_t *path, size_t capacity, const struct retention *retention,
                            const wchar_t *extension) {
    if (swprintf_s(path, capacity, L"%ls\\%u.%ls", retention->directory,
                   retention_waves[retention->next], extension) < 0) {
        fwprintf(stderr, L"windows_monitor: retention checkpoint path is too long\n");
        return FALSE;
    }
    return TRUE;
}

/** Samples the paused launcher once its job has no active workload descendants, then acknowledges the checkpoint. */
static BOOL retention_checkpoint(HANDLE process, HANDLE job, struct retention *retention) {
    if (retention->directory == NULL || retention->next == _countof(retention_waves)) {
        return TRUE;
    }
    wchar_t path[COMMAND_CAPACITY];
    if (!checkpoint_path(path, _countof(path), retention, L"ready")) {
        return FALSE;
    }
    DWORD attributes = GetFileAttributesW(path);
    if (attributes == INVALID_FILE_ATTRIBUTES) {
        DWORD error = GetLastError();
        if (error == ERROR_FILE_NOT_FOUND) {
            return TRUE;
        }
        report_error(L"read retention checkpoint", error);
        return FALSE;
    }
    if ((attributes & FILE_ATTRIBUTE_DIRECTORY) != 0) {
        fwprintf(stderr, L"windows_monitor: expected a retention checkpoint file\n");
        return FALSE;
    }
    JOBOBJECT_BASIC_ACCOUNTING_INFORMATION counts;
    if (!job_accounting(job, &counts)) {
        return FALSE;
    }
    if (counts.ActiveProcesses != 1) {
        // The launcher waits for this acknowledgement with its own bounded deadline.
        return TRUE;
    }
    PROCESS_MEMORY_COUNTERS_EX memory = {.cb = sizeof(memory)};
    DWORD handles;
    if (!GetProcessMemoryInfo(process, (PROCESS_MEMORY_COUNTERS *) &memory, sizeof(memory)) ||
            !GetProcessHandleCount(process, &handles)) {
        report_error(L"sample quiescent launcher resources", GetLastError());
        return FALSE;
    }
    if (handles == 0 || memory.WorkingSetSize == 0 || memory.PrivateUsage == 0) {
        fwprintf(stderr, L"windows_monitor: incomplete resources at retention checkpoint %u\n",
                 retention_waves[retention->next]);
        return FALSE;
    }
    retention->points[retention->next] =
        (struct process_sample) {handles, memory.WorkingSetSize, memory.PrivateUsage};
    if (!checkpoint_path(path, _countof(path), retention, L"ack")) {
        return FALSE;
    }
    HANDLE acknowledgement = CreateFileW(path, GENERIC_WRITE, 0, NULL, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, NULL);
    if (acknowledgement == INVALID_HANDLE_VALUE) {
        report_error(L"create retention acknowledgement", GetLastError());
        return FALSE;
    }
    if (!CloseHandle(acknowledgement)) {
        report_error(L"close retention acknowledgement", GetLastError());
        return FALSE;
    }
    ++retention->next;
    return TRUE;
}

/** Converts a relative performance counter interval to nanoseconds. */
static unsigned long long wall_nanos(LARGE_INTEGER end, LARGE_INTEGER start, LARGE_INTEGER frequency) {
    return (unsigned long long) ((double) (end.QuadPart - start.QuadPart) * 1e9 / (double) frequency.QuadPart);
}

/** Converts a Windows CPU time in 100 ns units to nanoseconds. */
static unsigned long long cpu_nanos(FILETIME time) {
    ULARGE_INTEGER ticks = {.LowPart = time.dwLowDateTime, .HighPart = time.dwHighDateTime};
    return ticks.QuadPart * 100;
}

/**
 * Writes wall time, CPU time, peak working set, peak handles, sample count and job counts.
 * For retention, appends each checkpoint's handles, working set and private committed bytes.
 * Preserves any file already at the requested path.
 */
static BOOL write_metrics(const wchar_t *path, unsigned long long elapsed, unsigned long long cpu,
                          const struct samples *observed, const JOBOBJECT_BASIC_ACCOUNTING_INFORMATION *counts,
                          const struct retention *retention) {
    char row[768];
    int length = snprintf(row, sizeof(row), "%llu %llu %llu %lu %llu %lu %lu", elapsed, cpu, observed->peak_working_set,
                          observed->peak_handles, observed->count, counts->TotalProcesses, counts->ActiveProcesses);
    if (length <= 0 || (size_t) length >= sizeof(row)) {
        fwprintf(stderr, L"windows_monitor: metrics row exceeds its buffer\n");
        return FALSE;
    }
    for (size_t index = 0; index < retention->next; ++index) {
        const struct process_sample *point = &retention->points[index];
        size_t available = sizeof(row) - (size_t) length;
        int added = snprintf(row + length, available, " %lu %llu %llu",
                             point->handles, point->working_set, point->private_bytes);
        if (added <= 0 || (size_t) added >= available) {
            fwprintf(stderr, L"windows_monitor: retention metrics exceed their buffer\n");
            return FALSE;
        }
        length += added;
    }
    row[length++] = '\n';
    HANDLE file = CreateFileW(path, GENERIC_WRITE, 0, NULL, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, NULL);
    if (file == INVALID_HANDLE_VALUE) {
        report_error(L"create metrics file", GetLastError());
        return FALSE;
    }
    DWORD bytes = 0;
    BOOL written = WriteFile(file, row, (DWORD) length, &bytes, NULL);
    DWORD error = written ? ERROR_WRITE_FAULT : GetLastError();
    BOOL closed = CloseHandle(file);
    if (!written || bytes != (DWORD) length || !closed) {
        report_error(L"write metrics file", closed ? error : GetLastError());
        DeleteFileW(path);
        return FALSE;
    }
    return TRUE;
}

/** Runs a launcher with its original arguments, enforcing its deadline and collecting process resources. */
static int monitor(const wchar_t *launcher, wchar_t *command, const wchar_t *metrics, unsigned long seconds,
                   const wchar_t *retention_directory) {
    LARGE_INTEGER frequency, started, current;
    if (!QueryPerformanceFrequency(&frequency)) {
        report_error(L"QueryPerformanceFrequency", GetLastError());
        return 1;
    }
    HANDLE job = cleanup_job();
    if (job == NULL) {
        return 1;
    }
    PROCESS_INFORMATION child;
    if (!spawn(launcher, command, job, &child, &started)) {
        CloseHandle(job);
        return 1;
    }

    int status = 1;
    struct samples observed = {0};
    struct retention retention = {.directory = retention_directory};
    if (!observe(child.hProcess, &observed)) {
        goto cleanup;
    }
    if (ResumeThread(child.hThread) == (DWORD) -1) {
        report_error(L"ResumeThread", GetLastError());
        goto cleanup;
    }

    const unsigned long long deadline = seconds * 1000000000ULL;
    unsigned long long elapsed;
    for (;;) {
        DWORD wait = WaitForSingleObject(child.hProcess, SAMPLE_INTERVAL_MILLIS);
        if (wait != WAIT_OBJECT_0 && wait != WAIT_TIMEOUT) {
            report_error(L"WaitForSingleObject", GetLastError());
            goto cleanup;
        }
        if (!QueryPerformanceCounter(&current)) {
            report_error(L"QueryPerformanceCounter", GetLastError());
            goto cleanup;
        }
        elapsed = wall_nanos(current, started, frequency);
        if (wait == WAIT_OBJECT_0) {
            break;
        }
        if (elapsed >= deadline) {
            fwprintf(stderr, L"windows_monitor: launcher exceeded %lu seconds\n", seconds);
            status = TIMEOUT_EXIT;
            goto cleanup;
        }
        if (!observe(child.hProcess, &observed) || !retention_checkpoint(child.hProcess, job, &retention)) {
            goto cleanup;
        }
    }

    DWORD exit_code;
    if (!GetExitCodeProcess(child.hProcess, &exit_code)) {
        report_error(L"GetExitCodeProcess", GetLastError());
        goto cleanup;
    }
    if (exit_code != 0) {
        status = (int) exit_code;
        goto cleanup;
    }
    JOBOBJECT_BASIC_ACCOUNTING_INFORMATION counts;
    if (!verify_job_exit(job, &counts)) {
        goto cleanup;
    }
    if (retention.directory != NULL && retention.next != _countof(retention_waves)) {
        fwprintf(stderr, L"windows_monitor: incomplete launcher retention checkpoints\n");
        goto cleanup;
    }
    FILETIME created, exited, kernel, user;
    if (!GetProcessTimes(child.hProcess, &created, &exited, &kernel, &user)) {
        report_error(L"GetProcessTimes", GetLastError());
        goto cleanup;
    }
    if (elapsed == 0 || observed.peak_working_set == 0 || observed.peak_handles == 0 || observed.count == 0) {
        fwprintf(stderr, L"windows_monitor: incomplete launcher observations\n");
        goto cleanup;
    }
    if (write_metrics(metrics, elapsed, cpu_nanos(kernel) + cpu_nanos(user), &observed, &counts, &retention)) {
        status = 0;
    }

cleanup:
    CloseHandle(job);
    WaitForSingleObject(child.hProcess, 5000);
    CloseHandle(child.hThread);
    CloseHandle(child.hProcess);
    return status;
}

/** Accepts a positive timeout, a new metrics file and an absolute launcher path with arguments. */
int wmain(int argc, wchar_t **argv) {
    if (argc < 4 || argv[1][0] < L'0' || argv[1][0] > L'9') {
        fwprintf(stderr, L"Usage: windows_monitor TIMEOUT_SECONDS METRICS LAUNCHER [ARGUMENTS]\n");
        return 1;
    }
    wchar_t *end;
    errno = 0;
    unsigned long seconds = wcstoul(argv[1], &end, 10);
    if (seconds == 0 || errno != 0 || *end != L'\0') {
        fwprintf(stderr, L"windows_monitor: expected a positive timeout in seconds\n");
        return 1;
    }
    wchar_t *command = malloc(COMMAND_CAPACITY * sizeof(*command));
    if (command == NULL) {
        fwprintf(stderr, L"windows_monitor: cannot allocate a command line\n");
        return 1;
    }
    size_t length = 0;
    for (int index = 3; index < argc; ++index) {
        if ((index > 3 && !append(command, &length, L' ', 1)) ||
                !append_argument(command, &length, argv[index])) {
            fwprintf(stderr, L"windows_monitor: launcher command exceeds the Windows limit\n");
            free(command);
            return 1;
        }
    }
    command[length] = L'\0';
    wchar_t *retention_directory = NULL;
    if (_wdupenv_s(&retention_directory, NULL, L"MXC_PERF_RETENTION_DIR") != 0) {
        fwprintf(stderr, L"windows_monitor: cannot read retention directory\n");
        free(command);
        return 1;
    }
    if (retention_directory != NULL &&
            (retention_directory[0] == L'\0' || wcslen(retention_directory) > COMMAND_CAPACITY - 16)) {
        fwprintf(stderr, L"windows_monitor: invalid retention directory length\n");
        free(retention_directory);
        free(command);
        return 1;
    }
    int status = monitor(argv[3], command, argv[2], seconds, retention_directory);
    free(retention_directory);
    free(command);
    return status;
}
