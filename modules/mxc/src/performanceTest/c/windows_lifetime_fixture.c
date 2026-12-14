#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdlib.h>

/* Models a Windows downcall that borrows Java-owned memory until released. */
struct lifetime_fixture {
    HANDLE gate;
    volatile LONG calls;
    volatile LONG observed;
    volatile LONG finished;
};

/** Allocates one checked manual-reset event and its fixture storage. */
__declspec(dllexport) void *mxc_test_lifetime_create(void) {
    struct lifetime_fixture *fixture = calloc(1, sizeof(*fixture));
    if (fixture == NULL) return NULL;
    fixture->gate = CreateEventW(NULL, TRUE, FALSE, NULL);
    if (fixture->gate == NULL) {
        free(fixture);
        return NULL;
    }
    return fixture;
}

/** Holds the borrowed address until the test signals the event. */
__declspec(dllexport) int mxc_test_lifetime_block(void *opaque, const int *borrowed) {
    struct lifetime_fixture *fixture = opaque;
    if (InterlockedIncrement(&fixture->calls) != 1 || WaitForSingleObject(fixture->gate, INFINITE) != WAIT_OBJECT_0) {
        return -1;
    }
    int observed = *borrowed;
    InterlockedExchange(&fixture->observed, observed);
    InterlockedExchange(&fixture->finished, 1);
    return observed;
}

/** Reports entry into the downcall while the gate is still closed. */
__declspec(dllexport) int mxc_test_lifetime_calls(void *opaque) {
    struct lifetime_fixture *fixture = opaque;
    return InterlockedCompareExchange(&fixture->calls, 0, 0);
}

/** Opens the gate and reports whether Windows accepted the signal. */
__declspec(dllexport) int mxc_test_lifetime_release(void *opaque) {
    struct lifetime_fixture *fixture = opaque;
    return SetEvent(fixture->gate) ? 0 : -1;
}

/** Reports the value read from the pointer after the gate opened. */
__declspec(dllexport) int mxc_test_lifetime_observed(void *opaque) {
    struct lifetime_fixture *fixture = opaque;
    return InterlockedCompareExchange(&fixture->observed, 0, 0);
}

/** Closes the event before freeing storage, after the owner confirms the downcall returned. */
__declspec(dllexport) int mxc_test_lifetime_destroy(void *opaque) {
    struct lifetime_fixture *fixture = opaque;
    if (mxc_test_lifetime_calls(fixture) != 0 && InterlockedCompareExchange(&fixture->finished, 0, 0) != 1) {
        return -1;
    }
    if (!CloseHandle(fixture->gate)) return -1;
    free(fixture);
    return 0;
}
