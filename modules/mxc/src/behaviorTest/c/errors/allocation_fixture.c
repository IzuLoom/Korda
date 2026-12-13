#include <stdint.h>
#include <stdlib.h>

/* This fixture is used serially in a fresh test process. */
static uint32_t live;
static uint32_t releases;

void *allocation_acquire(void) {
    void *resource = malloc(1);
    if (resource != NULL) live++;
    return resource;
}

void allocation_release(void *resource) {
    if (resource == NULL || live == 0) abort();
    free(resource);
    live--;
    releases++;
}

uint32_t allocation_live(void) { return live; }
uint32_t allocation_releases(void) { return releases; }
