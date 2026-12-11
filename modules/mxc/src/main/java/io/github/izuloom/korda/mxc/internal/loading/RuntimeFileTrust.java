package io.github.izuloom.korda.mxc.internal.loading;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;

interface RuntimeFileTrust {
    FileAttribute<?> attributes(int mode);

    void checkAncestor(Path path, boolean external) throws IOException;

    void checkFile(Path path, boolean directory, boolean external, int expectedMode) throws IOException;

    void sealFile(Path path, boolean executable) throws IOException;

    record Posix(long uid) implements RuntimeFileTrust {
        private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

        @Override
        public FileAttribute<?> attributes(int mode) {
            return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions(mode)));
        }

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

        @Override
        public void sealFile(Path path, boolean executable) throws IOException {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions(executable ? 0500 : 0400)));
        }

        private static void checkType(Path path, boolean directory) {
            LoadFailure.require(!Files.isSymbolicLink(path)
                    && (directory ? Files.isDirectory(path, NOFOLLOW) : Files.isRegularFile(path, NOFOLLOW)),
                    "Unsafe native file or directory type");
        }

        private static long owner(Path path) throws IOException {
            return Integer.toUnsignedLong((Integer) Files.getAttribute(path, "unix:uid", NOFOLLOW));
        }

        private static int mode(Path path) throws IOException {
            return (Integer) Files.getAttribute(path, "unix:mode", NOFOLLOW);
        }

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
