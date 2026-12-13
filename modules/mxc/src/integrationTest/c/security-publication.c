#define _POSIX_C_SOURCE 200809L

#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <time.h>
#include <unistd.h>

#define PATH_CAPACITY 4096
#define REVISION_REPEATS 256

static const char first_revision[] = "revision one\n";
static const char second_revision[] = "revision two\n";
static const char volume_before[] = "korda mxc volume before\n";
static const char volume_after[] = "korda mxc volume after\n";

/** Join one fixture filename to its bounded directory path. */
static int child_path(char *result, const char *directory, const char *name) {
    int count = snprintf(result, PATH_CAPACITY, "%s/%s", directory, name);
    return count >= 0 && count < PATH_CAPACITY;
}

/** Read a bounded file while leaving the descriptor open for mount observations. */
static ssize_t fixture_read(int fd, char *buffer, size_t capacity) {
    size_t offset = 0;
    while (offset < capacity) {
        ssize_t length = read(fd, buffer + offset, capacity - offset);
        if (length < 0 && errno == EINTR) continue;
        if (length < 0) return -1;
        if (length == 0) return (ssize_t) offset;
        offset += (size_t) length;
    }
    return -1;
}

/** Write all bytes to an existing fixture, or create an exclusively owned witness. */
static int fixture_write(const char *path, const char *bytes, int flags) {
    int fd = open(path, O_WRONLY | O_CLOEXEC | flags, 0600);
    if (fd < 0) return errno;
    size_t size = strlen(bytes);
    size_t offset = 0;
    int failure = 0;
    while (offset < size) {
        ssize_t count = write(fd, bytes + offset, size - offset);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) {
            failure = count < 0 ? errno : EIO;
            break;
        }
        offset += (size_t) count;
    }
    if (close(fd) && !failure) failure = errno;
    return failure;
}

/** Compare the exact contents observed through an ordinary file open. */
static int content_equals(const char *path, const char *expected) {
    char bytes[128];
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t count = fixture_read(fd, bytes, sizeof(bytes));
    return close(fd) == 0 && count == (ssize_t) strlen(expected) && !memcmp(bytes, expected, (size_t) count);
}

/** Distinguish the two complete documents and reject partial data from either revision. */
static int observed_revision(int fd) {
    char bytes[(sizeof(first_revision) - 1) * REVISION_REPEATS + 1];
    ssize_t length = fixture_read(fd, bytes, sizeof(bytes));
    size_t width = sizeof(first_revision) - 1;
    if (length != (ssize_t) (width * REVISION_REPEATS)) return -1;
    const char *revision = NULL;
    if (!memcmp(bytes, first_revision, width)) revision = first_revision;
    if (!memcmp(bytes, second_revision, width)) revision = second_revision;
    if (!revision) return -1;
    for (size_t index = 1; index < REVISION_REPEATS; index++) {
        if (memcmp(bytes + index * width, revision, width)) return -1;
    }
    return revision == first_revision ? 0 : 1;
}

/** Observed state of the one explicit mount of interest. */
struct mount_boundary {
    int id;
    int parent;
    int readonly;
};

/** Escape a kernel mount path using the mountinfo octal format. */
static int mount_path(const char *path, char *escaped) {
    size_t out = 0;
    for (const unsigned char *part = (const unsigned char *) path; *part; part++) {
        int needs_escape = *part == '\\' || *part == '\t' || *part == '\n' || *part == ' ';
        if (out + (needs_escape ? 4 : 1) >= PATH_CAPACITY) return 0;
        if (needs_escape) {
            int written = snprintf(escaped + out, PATH_CAPACITY - out, "\\%03o", (unsigned int) *part);
            if (written != 4) return 0;
            out += 4;
        } else {
            escaped[out++] = (char) *part;
        }
    }
    escaped[out] = '\0';
    return 1;
}

/** Require exactly one mountpoint row whose path equals the requested directory. */
static int locate_mount(const char *path, struct mount_boundary *boundary) {
    char escaped[PATH_CAPACITY];
    if (!mount_path(path, escaped)) return 0;
    FILE *table = fopen("/proc/self/mountinfo", "r");
    if (!table) return 0;
    char *line = NULL;
    size_t capacity = 0;
    int count = 0;
    while (getline(&line, &capacity, table) >= 0) {
        char *save = NULL;
        char *fields[6];
        fields[0] = strtok_r(line, " ", &save);
        for (size_t index = 1; index < 6; index++) fields[index] = strtok_r(NULL, " ", &save);
        if (!fields[5] || strcmp(fields[4], escaped)) continue;
        count++;
        boundary->id = atoi(fields[0]);
        boundary->parent = atoi(fields[1]);
        boundary->readonly = 0;
        char *option_save = NULL;
        for (char *option = strtok_r(fields[5], ",", &option_save); option;
                option = strtok_r(NULL, ",", &option_save)) {
            if (!strcmp(option, "ro")) boundary->readonly = 1;
        }
    }
    int ok = !ferror(table) && count == 1 && boundary->id > 0;
    free(line);
    if (fclose(table)) return 0;
    return ok;
}

/** Read the kernel mount ID of the actually opened version, including symlink traversals. */
static int file_mount(int fd) {
    char path[128];
    if (snprintf(path, sizeof(path), "/proc/self/fdinfo/%d", fd) <= 0) return -1;
    FILE *information = fopen(path, "r");
    if (!information) return -1;
    char line[256];
    int result = -1;
    while (fgets(line, sizeof(line), information)) {
        if (sscanf(line, "mnt_id:%d", &result) == 1) break;
    }
    if (fclose(information)) return -1;
    return result;
}

/** Test explicit grants, path equivalence, read-only EROFS and an independent writable control. */
static int volume(const char *directory, const char *witness) {
    char plain[PATH_CAPACITY], dotted[PATH_CAPACITY], alias[PATH_CAPACITY], link[32];
    if (!child_path(plain, directory, "document") || !child_path(dotted, directory, "./document")
            || !child_path(alias, directory, "same-document")) return 1;
    ssize_t length = readlink(alias, link, sizeof(link));
    struct stat regular, linked;
    if (length != 8 || memcmp(link, "document", 8) || stat(plain, &regular) || stat(alias, &linked)
            || regular.st_dev != linked.st_dev || regular.st_ino != linked.st_ino || !S_ISREG(regular.st_mode)) return 1;
    if (!content_equals(plain, volume_before) || !content_equals(dotted, volume_before)
            || !content_equals(alias, volume_before)) return 1;
    struct mount_boundary boundary = {0};
    struct statvfs attributes;
    if (!locate_mount(directory, &boundary) || statvfs(directory, &attributes)) return 1;
    int readonly = (attributes.f_flag & ST_RDONLY) != 0;
    if (boundary.readonly != readonly) return 1;
    int failure = fixture_write(plain, volume_after, O_TRUNC);
    if (failure != (readonly ? EROFS : 0) || !content_equals(alias, readonly ? volume_before : volume_after)) return 1;
    if (fixture_write(witness, volume_before, O_CREAT | O_EXCL) || !content_equals(witness, volume_before)
            || unlink(witness)) return 1;
    printf("{\"mountpoint\":true,\"readonly\":%s,\"writeErrno\":%d}\n", readonly ? "true" : "false", failure);
    return 0;
}

/** Report a monotonic end time, bounding all synchronization with the host publisher. */
static time_t deadline_after(time_t seconds) {
    struct timespec now;
    return clock_gettime(CLOCK_MONOTONIC, &now) ? 0 : now.tv_sec + seconds;
}

/** Yield between publication observations without using any shell commands. */
static int await_tick(time_t deadline) {
    struct timespec delay = {.tv_nsec = 5000000};
    struct timespec now;
    if (!deadline || clock_gettime(CLOCK_MONOTONIC, &now) || now.tv_sec >= deadline) return 0;
    return nanosleep(&delay, NULL) == 0 || errno == EINTR;
}

/** Read the current ordinary document while the host publishes complete replacements. */
static int ordinary(const char *directory) {
    char current[PATH_CAPACITY], ready[PATH_CAPACITY], second[PATH_CAPACITY], restored[PATH_CAPACITY];
    char done[PATH_CAPACITY], counts[PATH_CAPACITY];
    if (!child_path(current, directory, "current") || !child_path(ready, directory, "ready")
            || !child_path(second, directory, "saw-second") || !child_path(restored, directory, "saw-restored")
            || !child_path(done, directory, "published") || !child_path(counts, directory, "counts")) return 1;
    int fd = open(current, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 1;
    int initial = observed_revision(fd);
    if (close(fd) || initial != 0 || fixture_write(ready, "1", O_TRUNC)) return 1;
    unsigned int observed[2] = {1, 0};
    int seen_restored = 0;
    time_t deadline = deadline_after(35);
    do {
        fd = open(current, O_RDONLY | O_CLOEXEC);
        if (fd < 0) return 1;
        int revision = observed_revision(fd);
        if (close(fd) || revision < 0) return 1;
        observed[revision]++;
        if (revision == 1 && observed[1] == 1 && fixture_write(second, "1", O_TRUNC)) return 1;
        if (revision == 0 && observed[1] && !seen_restored) {
            if (fixture_write(restored, "1", O_TRUNC)) return 1;
            seen_restored = 1;
        }
        if (!await_tick(deadline)) return 1;
    } while (!content_equals(done, "1"));
    fd = open(current, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 1;
    int final = observed_revision(fd);
    if (close(fd) || final != 0 || observed[1] == 0 || !seen_restored) return 1;
    char report[64];
    if (snprintf(report, sizeof(report), "%u %u\n", observed[0], observed[1]) <= 0
            || fixture_write(counts, report, O_TRUNC)) return 1;
    puts("korda-mxc-public-security-control");
    return 0;
}

/** Check each complete read-only generation, then acknowledge via a different writable mount. */
static int readonly_publication(const char *document, const char *writable, const char *first, const char *second) {
    if (strlen(first) != 64 || strlen(second) != 64) return 1;
    struct stat previous = {0};
    time_t deadline = deadline_after(35);
    fputs("[", stdout);
    for (int phase = 0; phase < 3; phase++) {
        struct stat observation;
        int revision;
        for (;;) {
            int fd = open(document, O_RDONLY | O_CLOEXEC);
            if (fd < 0) return 1;
            struct statvfs filesystem;
            int failed = fstat(fd, &observation) || fstatvfs(fd, &filesystem);
            revision = observed_revision(fd);
            if (close(fd) || failed || !(filesystem.f_flag & ST_RDONLY) || revision < 0) return 1;
            if (phase == 0 || observation.st_dev != previous.st_dev || observation.st_ino != previous.st_ino) break;
            if (!await_tick(deadline)) return 1;
        }
        if (revision != phase % 2) return 1;
        int fd = open(document, O_RDWR | O_CLOEXEC);
        if (fd >= 0) {
            close(fd);
            return 1;
        }
        int failure = errno;
        if (failure != EROFS) return 1;
        char name[16], witness[PATH_CAPACITY];
        if (snprintf(name, sizeof(name), "seen-%d", phase) <= 0 || !child_path(witness, writable, name)) return 1;
        const char *digest = phase == 1 ? second : first;
        if (fixture_write(witness, digest, O_TRUNC) || !content_equals(witness, digest)) return 1;
        printf("%s{\"device\":%" PRIuMAX ",\"inode\":%" PRIuMAX ",\"sha256\":\"%s\",\"readonly\":true,\"writeErrno\":%d}",
            phase == 0 ? "" : ",", (uintmax_t) observation.st_dev, (uintmax_t) observation.st_ino, digest, failure);
        previous = observation;
    }
    puts("]");
    return 0;
}

/** Follow a replaced independent alias and verify its opened descriptor belongs to the intended mount. */
static int select_version(const char *alias, const char *stage, const char *directory,
        const char *version, struct mount_boundary boundary) {
    char target[PATH_CAPACITY], observed[PATH_CAPACITY], data[16];
    if (!child_path(target, directory, "revision") || symlink(target, stage) || rename(stage, alias)) return 0;
    ssize_t name_size = readlink(alias, observed, sizeof(observed));
    if (name_size != (ssize_t) strlen(target) || memcmp(target, observed, (size_t) name_size)) return 0;
    int fd = open(alias, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    struct statvfs filesystem;
    ssize_t size = fixture_read(fd, data, sizeof(data));
    int matched = size == (ssize_t) strlen(version) && !memcmp(data, version, (size_t) size)
        && file_mount(fd) == boundary.id && !fstatvfs(fd, &filesystem)
        && ((filesystem.f_flag & ST_RDONLY) != 0) == boundary.readonly;
    return close(fd) == 0 && matched;
}

/** Verify a writable child mount within a read-only catalog and ordinary alias selections. */
static int mounted(const char *catalog, const char *scratch) {
    char draft[PATH_CAPACITY], alias[PATH_CAPACITY], stage[PATH_CAPACITY], marker[PATH_CAPACITY], edits[PATH_CAPACITY];
    if (!child_path(draft, catalog, "drafts") || !child_path(alias, scratch, "selected-version")
            || !child_path(stage, scratch, "next-version") || !child_path(marker, catalog, "write-control")
            || !child_path(edits, draft, "write-control")) return 1;
    struct mount_boundary published = {0}, unpublished = {0};
    if (!locate_mount(catalog, &published) || !locate_mount(draft, &unpublished) || published.id == unpublished.id
            || unpublished.parent != published.id || !published.readonly || unpublished.readonly) return 1;
    int observed = select_version(alias, stage, catalog, "published", published)
        && select_version(alias, stage, draft, "draft", unpublished)
        && select_version(alias, stage, catalog, "published", published);
    int cleaned = !unlink(alias);
    if (unlink(stage) && errno != ENOENT) cleaned = 0;
    if (!observed || !cleaned) return 1;
    int first = fixture_write(edits, "first", O_TRUNC);
    int second = fixture_write(marker, "readonly-control", O_TRUNC);
    int final = fixture_write(edits, "restored", O_TRUNC);
    if (first || second != EROFS || final) return 1;
    printf("{\"nestedMount\":true,\"mountReadOnly\":[true,false],\"aliasSelections\":[[\"published\",true],"
        "[\"draft\",false],[\"published\",true]],\"directWriteErrnos\":[%d,%d,%d]}\n", first, second, final);
    return 0;
}

/** Dispatch the isolated filesystem workload requested by the qualification task. */
int main(int argc, char **argv) {
    if (argc == 4 && !strcmp(argv[1], "volume")) return volume(argv[2], argv[3]);
    if (argc == 3 && !strcmp(argv[1], "ordinary")) return ordinary(argv[2]);
    if (argc == 6 && !strcmp(argv[1], "readonly-publication")) {
        return readonly_publication(argv[2], argv[3], argv[4], argv[5]);
    }
    if (argc == 4 && !strcmp(argv[1], "mounted")) return mounted(argv[2], argv[3]);
    return 1;
}
