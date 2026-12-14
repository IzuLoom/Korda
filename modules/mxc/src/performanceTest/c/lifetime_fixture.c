#include <pthread.h>
#include <stdlib.h>

#ifdef __APPLE__
#include "macos_metrics.h"

/** Exposes the five process measurements to the JVM and Native Image through the test-only library. */
int mxc_test_lifetime_snapshot(uint64_t *counts) {
    return macos_snapshot(counts);
}
#endif

/* Controlled blocking downcall; this is not an MXC backend implementation. */
struct lifetime_fixture {
    pthread_mutex_t lock;
    pthread_cond_t condition;
    int calls;
    int released;
    int finished;
    int observed;
};

void *mxc_test_lifetime_create(void) {
    struct lifetime_fixture *fixture = calloc(1, sizeof(*fixture));
    if (fixture == NULL) return NULL;
    if (pthread_mutex_init(&fixture->lock, NULL) != 0) {
        free(fixture);
        return NULL;
    }
    if (pthread_cond_init(&fixture->condition, NULL) != 0) {
        pthread_mutex_destroy(&fixture->lock);
        free(fixture);
        return NULL;
    }
    return fixture;
}

int mxc_test_lifetime_block(void *opaque, const int *borrowed) {
    struct lifetime_fixture *fixture = opaque;
    pthread_mutex_lock(&fixture->lock);
    fixture->calls++;
    while (!fixture->released) pthread_cond_wait(&fixture->condition, &fixture->lock);
    fixture->observed = *borrowed;
    fixture->finished = 1;
    int observed = fixture->observed;
    pthread_mutex_unlock(&fixture->lock);
    return observed;
}

int mxc_test_lifetime_calls(void *opaque) {
    struct lifetime_fixture *fixture = opaque;
    pthread_mutex_lock(&fixture->lock);
    int calls = fixture->calls;
    pthread_mutex_unlock(&fixture->lock);
    return calls;
}

void mxc_test_lifetime_release(void *opaque) {
    struct lifetime_fixture *fixture = opaque;
    pthread_mutex_lock(&fixture->lock);
    fixture->released = 1;
    pthread_cond_broadcast(&fixture->condition);
    pthread_mutex_unlock(&fixture->lock);
}

int mxc_test_lifetime_observed(void *opaque) {
    struct lifetime_fixture *fixture = opaque;
    pthread_mutex_lock(&fixture->lock);
    int observed = fixture->observed;
    pthread_mutex_unlock(&fixture->lock);
    return observed;
}

int mxc_test_lifetime_destroy(void *opaque) {
    struct lifetime_fixture *fixture = opaque;
    pthread_mutex_lock(&fixture->lock);
    if (fixture->calls != 0 && !fixture->finished) {
        pthread_mutex_unlock(&fixture->lock);
        return -1;
    }
    pthread_mutex_unlock(&fixture->lock);
    pthread_cond_destroy(&fixture->condition);
    pthread_mutex_destroy(&fixture->lock);
    free(fixture);
    return 0;
}
