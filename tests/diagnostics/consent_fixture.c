/* Callback mechanism only. This fixture never claims Linux engine consent behavior. */
#include <pthread.h>
#include <stdint.h>

typedef int32_t (*presenter)(const char *, void *);
struct invocation { presenter callback; const char *prompt; void *context; int32_t result; };
static void *invoke(void *argument) {
    struct invocation *value = argument;
    value->result = value->callback(value->prompt, value->context);
    return NULL;
}

int32_t fixture_present(presenter callback, void *context, const char *prompt, int32_t native_thread) {
    if (!callback) return -100;
    struct invocation value = {callback, prompt, context, -101};
    if (!native_thread) return callback(prompt, context);
    pthread_t thread;
    if (pthread_create(&thread, NULL, invoke, &value)) return -102;
    if (pthread_join(thread, NULL)) return -103;
    return value.result;
}
