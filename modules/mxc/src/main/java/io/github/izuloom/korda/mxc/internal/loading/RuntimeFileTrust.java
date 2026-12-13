package io.github.izuloom.korda.mxc.internal.loading;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;

/** Enforces platform specific permissions for files and directories used to load native resources. */
interface RuntimeFileTrust {
    /** Returns the file attribute needed to create an entry with the requested private mode. */
    FileAttribute<?> attributes(int mode);

    /** Validates the ownership and permissions of a runtime path ancestor. */
    void checkAncestor(Path path, boolean external) throws IOException;

    /** Validates a runtime entry's type, ownership and permissions for its trust mode. */
    void checkFile(Path path, boolean directory, boolean external, int expectedMode) throws IOException;

    /** Seals a cache file against writes after it has been populated. */
    void sealFile(Path path, boolean executable) throws IOException;

    /** Validates Unix file ownership and permission bits for the effective user. */
    record Posix(long uid) implements RuntimeFileTrust {
        /** Reads entry metadata without dereferencing a symbolic link. */
        private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

        /** Converts a private mode to an attribute applied atomically at creation. */
        @Override
        public FileAttribute<?> attributes(int mode) {
            return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions(mode)));
        }

        /** Checks cache ancestors or applies the stricter external runtime directory policy. */
        @Override
        public void checkAncestor(Path path, boolean external) throws IOException {
            if (external) {
                checkFile(path, true, true, 0);
                return;
            }
            checkType(path, true);
            long owner = owner(path);
            LoadFailure.require(owner == uid || owner == 0, "Unexpected cache ancestor owner");
            int permissions = mode(path);
            // A root-owned sticky directory cannot rename another user's private child.
            LoadFailure.require((permissions & 0022) == 0 || owner == 0 && (permissions & 01000) != 0,
                    "Writable cache ancestors require root ownership and the sticky bit");
        }

        /** Validates a Unix entry against the private cache permissions or external ownership rules. */
        @Override
        public void checkFile(Path path, boolean directory, boolean external, int expectedMode) throws IOException {
            checkType(path, directory);
            long owner = owner(path);
            int mode = mode(path);
            if (external) {
                LoadFailure.require((owner == uid || owner == 0) && (mode & 0022) == 0,
                        "External runtime must be owned by the effective UID or root and must not be group/other writable");
            } else {
                LoadFailure.require(owner == uid && (mode & 07777) == expectedMode,
                        "Unsafe native cache ownership or permissions");
            }
        }

        /** Removes write permissions and preserves owner execute permission when requested. */
        @Override
        public void sealFile(Path path, boolean executable) throws IOException {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions(executable ? 0500 : 0400)));
        }

        /** Requires a regular file or directory without following a symbolic link. */
        private static void checkType(Path path, boolean directory) {
            LoadFailure.require(!Files.isSymbolicLink(path)
                    && (directory ? Files.isDirectory(path, NOFOLLOW) : Files.isRegularFile(path, NOFOLLOW)),
                    "Unsafe native file or directory type");
        }

        /** Reads the unsigned Unix user identifier of the entry without following symbolic links. */
        private static long owner(Path path) throws IOException {
            return Integer.toUnsignedLong((Integer) Files.getAttribute(path, "unix:uid", NOFOLLOW));
        }

        /** Reads the Unix mode bits of the entry without following symbolic links. */
        private static int mode(Path path) throws IOException {
            return (Integer) Files.getAttribute(path, "unix:mode", NOFOLLOW);
        }

        /** Maps the supported private modes to POSIX permission strings. */
        private static String permissions(int mode) {
            return switch (mode) {
                case 0700 -> "rwx------";
                case 0600 -> "rw-------";
                case 0500 -> "r-x------";
                case 0400 -> "r--------";
                default -> throw new IllegalArgumentException("Unexpected private native file mode");
            };
        }
    }
}
