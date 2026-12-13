#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#include <windows.h>
typedef HMODULE library_handle;
#define open_library(path) LoadLibraryA(path)
#define symbol(library, name) GetProcAddress(library, name)
#define close_library(library) FreeLibrary(library)
#else
#include <dlfcn.h>
typedef void *library_handle;
#define open_library(path) dlopen(path, RTLD_NOW | RTLD_LOCAL)
#define symbol(library, name) dlsym(library, name)
#define close_library(library) dlclose(library)
#endif

/* Independent matching-host C ABI probe for a produced runtime. */
typedef struct error_detail {
    char *message_utf8;
    char *operation_utf8;
    char *native_code_utf8;
    char *remediation_utf8;
} error_detail;

typedef const char *(*version_fn)(void);
typedef char *(*discovery_fn)(void);
typedef void (*string_free_fn)(char *);
typedef void (*sandbox_free_fn)(void *);
typedef void (*detail_free_fn)(error_detail *);
typedef int32_t (*spawn_fn)(const char *, int32_t, void **, error_detail *);

int main(int argc, char **argv) {
    if (argc != 4) return 1;
    library_handle library = open_library(argv[1]);
    if (!library) {
#ifndef _WIN32
        fputs(dlerror(), stderr);
#endif
        return 2;
    }
    version_fn version = (version_fn)symbol(library, "mxc_version");
    discovery_fn available = (discovery_fn)symbol(library, "mxc_available_backends_json");
    discovery_fn platforms = (discovery_fn)symbol(library, "mxc_platform_support_json");
    string_free_fn string_free = (string_free_fn)symbol(library, "mxc_string_free");
    sandbox_free_fn sandbox_free = (sandbox_free_fn)symbol(library, "mxc_sandbox_free");
    detail_free_fn detail_free = (detail_free_fn)symbol(library, "mxc_error_detail_free");
    spawn_fn spawn = (spawn_fn)symbol(library, "mxc_spawn_json");
    if (!version || !available || !platforms || !string_free || !sandbox_free || !detail_free || !spawn) return 3;
    FILE *symbols = fopen(argv[3], "r");
    if (!symbols) return 9;
    unsigned expected;
    unsigned count = 0;
    char name[180];
    while (fscanf(symbols, "%u %179s", &expected, name) == 2) {
        if ((symbol(library, name) != NULL) != (expected != 0)) {
            fprintf(stderr, "Unexpected symbol availability: %s\n", name);
            return 10;
        }
        ++count;
    }
    if (!feof(symbols) || fclose(symbols) || count != 55) return 11;
    const char *observed_version = version();
    if (!observed_version || strcmp(observed_version, argv[2])) return 4;
    char *backend_json = available();
    char *platform_json = platforms();
    if (!backend_json || !platform_json) return 5;
    printf("{\"version\":\"%s\",\"discovery\":{\"mxc_available_backends_json\":%s,"
           "\"mxc_platform_support_json\":%s},\"malformedSpawnIterations\":64,\"symbolsChecked\":%u",
           observed_version, backend_json, platform_json, count);
    string_free(backend_json);
    string_free(platform_json);
#ifdef __linux__
    typedef const char *(*ssl_version_fn)(int);
    typedef unsigned long (*ssl_number_fn)(void);
    ssl_version_fn openssl_version = (ssl_version_fn)symbol(library, "OpenSSL_version");
    ssl_number_fn openssl_number = (ssl_number_fn)symbol(library, "OpenSSL_version_num");
    if (!openssl_version || !openssl_number) return 6;
    const char *ssl_text = openssl_version(0);
    if (!ssl_text || strncmp(ssl_text, "OpenSSL 3.", 10) || strpbrk(ssl_text, "\"\\\r\n")) return 7;
    printf(",\"opensslRuntime\":{\"versionText\":\"%s\",\"versionNumber\":\"%lx\"}", ssl_text, openssl_number());
#endif
    for (int i = 0; i < 64; ++i) {
        void *handle = NULL;
        error_detail detail = {0};
        int32_t status = spawn("{}", 0, &handle, &detail);
        int matched = status == 1 && !handle && detail.message_utf8 && detail.message_utf8[0];
        if (handle) sandbox_free(handle);
        detail_free(&detail);
        if (!matched || detail.message_utf8 || detail.operation_utf8 || detail.native_code_utf8 || detail.remediation_utf8) return 8;
    }
    puts("}");
    close_library(library);
    return 0;
}
