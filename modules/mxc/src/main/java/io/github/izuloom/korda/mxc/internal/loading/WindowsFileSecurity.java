package io.github.izuloom.korda.mxc.internal.loading;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_CHAR;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.nio.file.attribute.AclEntryPermission.*;

/** Windows owner/DACL and non-reparse file checks for the DLL and its parent directories. */
@SuppressWarnings("restricted")
final class WindowsFileSecurity implements RuntimeFileTrust {
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    private static final int FILE_ATTRIBUTE_DIRECTORY = 0x10;
    private static final int FILE_ATTRIBUTE_REPARSE_POINT = 0x400;
    private static final int NAME_SAM_COMPATIBLE = 2;
    private static final int NAME_CAPACITY = 1024;
    private static final Set<AclEntryPermission> REPLACE = EnumSet.of(
            DELETE, DELETE_CHILD, WRITE_ACL, WRITE_OWNER, WRITE_ATTRIBUTES, WRITE_NAMED_ATTRS);
    private static final Set<AclEntryPermission> MUTATE = EnumSet.of(
            DELETE, DELETE_CHILD, WRITE_ACL, WRITE_OWNER, WRITE_ATTRIBUTES, WRITE_NAMED_ATTRS, WRITE_DATA, APPEND_DATA);
    private static final Set<AclEntryPermission> READ = EnumSet.of(
            READ_DATA, READ_NAMED_ATTRS, EXECUTE, READ_ATTRIBUTES, READ_ACL, SYNCHRONIZE);

    private static final class Kernel {
        // Kernel32 is a Windows Known DLL. Resolve the remaining system imports by absolute path.
        static final SymbolLookup SYMBOLS = SymbolLookup.libraryLookup("kernel32.dll", Arena.global());
    }

    private final UserPrincipal user;
    private final Set<UserPrincipal> administrators;
    private final UserPrincipal ownerRights;
    private final MethodHandle fileAttributes;

    WindowsFileSecurity() throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            Linker linker = Linker.nativeLinker();
            SymbolLookup kernel = Kernel.SYMBOLS;
            var systemDirectory = linker.downcallHandle(kernel.find("GetSystemDirectoryW").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
            MemorySegment directory = arena.allocate(JAVA_CHAR, NAME_CAPACITY);
            int chars = (int) systemDirectory.invokeExact(directory, NAME_CAPACITY);
            if (chars <= 0 || chars >= NAME_CAPACITY) throw new IOException("Cannot resolve the Windows system directory");
            Path system = Path.of(directory.getString(0, StandardCharsets.UTF_16LE));
            if (!system.isAbsolute()) throw new IOException("Windows system directory is not absolute");
            fileAttributes = linker.downcallHandle(kernel.find("GetFileAttributesW").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS));
            SymbolLookup secur32 = SymbolLookup.libraryLookup(system.resolve("secur32.dll"), arena);
            var userName = linker.downcallHandle(secur32.find("GetUserNameExW").orElseThrow(),
                    FunctionDescriptor.of(JAVA_BYTE, JAVA_INT, ADDRESS, ADDRESS));
            MemorySegment name = arena.allocate(JAVA_CHAR, NAME_CAPACITY);
            MemorySegment length = arena.allocateFrom(JAVA_INT, NAME_CAPACITY);
            if ((byte) userName.invokeExact(NAME_SAM_COMPATIBLE, name, length) == 0) {
                throw new IOException("Cannot resolve the effective Windows account");
            }
            user = principal(name.getString(0, StandardCharsets.UTF_16LE));
            SymbolLookup advapi = SymbolLookup.libraryLookup(system.resolve("advapi32.dll"), arena);
            var accountSid = linker.downcallHandle(advapi.find("LookupAccountSidW").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
            administrators = Set.of(
                    principal(arena, accountSid, 5, 18), // Local System, S-1-5-18
                    principal(arena, accountSid, 5, 32, 544), // Built-in Administrators, S-1-5-32-544
                    principal(arena, accountSid, 5, 80, 956008885, 3418522649L, 1831038044, 1853292631, 2271478464L)); // TrustedInstaller
            ownerRights = principal(arena, accountSid, 3, 4); // OWNER RIGHTS, S-1-3-4
        } catch (IOException error) {
            throw error;
        } catch (Throwable error) {
            throw new IOException("Cannot establish Windows filesystem trust", error);
        }
    }

    private static UserPrincipal principal(String name) throws IOException {
        return FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(name);
    }

    private static UserPrincipal principal(Arena arena, MethodHandle lookup, int sidAuthority,
            long... subAuthorities) throws Throwable {
        // Windows SID with revision 1 and little-endian DWORD subauthorities.
        MemorySegment sid = arena.allocate(JAVA_INT, 2L + subAuthorities.length).fill((byte) 0);
        sid.set(JAVA_BYTE, 0, (byte) 1);
        sid.set(JAVA_BYTE, 1, (byte) subAuthorities.length);
        sid.set(JAVA_BYTE, 7, (byte) sidAuthority);
        for (int index = 0; index < subAuthorities.length; index++) {
            sid.setAtIndex(JAVA_INT, index + 2L, (int) subAuthorities[index]);
        }
        MemorySegment name = arena.allocate(JAVA_CHAR, NAME_CAPACITY);
        MemorySegment domain = arena.allocate(JAVA_CHAR, NAME_CAPACITY);
        MemorySegment size = arena.allocateFrom(JAVA_INT, NAME_CAPACITY);
        MemorySegment domainSize = arena.allocateFrom(JAVA_INT, NAME_CAPACITY);
        MemorySegment use = arena.allocate(JAVA_INT);
        if ((int) lookup.invokeExact(MemorySegment.NULL, sid, name, size, domain, domainSize, use) == 0) {
            throw new IOException("Cannot resolve a trusted Windows filesystem principal");
        }
        String account = name.getString(0, StandardCharsets.UTF_16LE);
        String authority = domain.getString(0, StandardCharsets.UTF_16LE);
        return principal(authority.isEmpty() ? account : authority + "\\" + account);
    }

    @Override
    public FileAttribute<?> attributes(int mode) {
        List<AclEntry> acl = privateAcl(mode);
        return new FileAttribute<List<AclEntry>>() {
            @Override public String name() { return "acl:acl"; }
            @Override public List<AclEntry> value() { return acl; }
        };
    }

    @Override
    public void checkAncestor(Path path, boolean external) throws IOException {
        AclFileAttributeView view = view(path, true);
        // ADD_FILE and ADD_SUBDIRECTORY do not replace an existing protected child.
        checkTrust(view, REPLACE);
    }

    @Override
    public void checkFile(Path path, boolean directory, boolean external, int mode) throws IOException {
        AclFileAttributeView view = view(path, directory);
        if (external) {
            checkTrust(view, MUTATE);
            return;
        }
        LoadFailure.require(trusted(view.getOwner()) && view.getAcl().equals(privateAcl(mode)),
                "Unsafe Windows native cache ownership or ACL");
    }

    @Override
    public void sealFile(Path path, boolean executable) throws IOException {
        view(path, false).setAcl(privateAcl(executable ? 0500 : 0400));
    }

    private List<AclEntry> privateAcl(int mode) {
        // Windows checks FILE_EXECUTE when mapping a DLL, including a non-executable manifest entry.
        Set<AclEntryPermission> permissions = mode == 0700 || mode == 0600
                ? EnumSet.allOf(AclEntryPermission.class) : READ;
        return List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(user)
                .setPermissions(permissions).build());
    }

    private void checkTrust(AclFileAttributeView view, Set<AclEntryPermission> blocked) throws IOException {
        LoadFailure.require(trusted(view.getOwner()), "Unexpected Windows runtime ancestor or file owner");
        List<AclEntry> acl = view.getAcl();
        LoadFailure.require(!acl.isEmpty(), "Windows native paths require an explicit or inherited ACL");
        for (AclEntry entry : acl) {
            if (entry.type() == AclEntryType.ALLOW && !entry.flags().contains(AclEntryFlag.INHERIT_ONLY)
                    && !trusted(entry.principal()) && !ownerRights.equals(entry.principal())) {
                LoadFailure.require(java.util.Collections.disjoint(entry.permissions(), blocked),
                        "Windows native path grants mutation rights to an unrelated principal");
            }
        }
    }

    private boolean trusted(UserPrincipal principal) {
        return user.equals(principal) || administrators.contains(principal);
    }

    private AclFileAttributeView view(Path path, boolean directory) throws IOException {
        int attributes;
        try (Arena arena = Arena.ofConfined()) {
            String value = path.toString();
            LoadFailure.require(path.isAbsolute() && !value.startsWith("\\\\"), "Windows native paths require a local drive");
            MemorySegment name = arena.allocateFrom("\\\\?\\" + value, StandardCharsets.UTF_16LE);
            attributes = (int) fileAttributes.invokeExact(name);
        } catch (IOException error) {
            throw error;
        } catch (RuntimeException error) {
            throw error;
        } catch (Throwable error) {
            throw new IOException("Cannot check Windows native path attributes", error);
        }
        LoadFailure.require(attributes != -1 && (attributes & FILE_ATTRIBUTE_REPARSE_POINT) == 0
                && ((attributes & FILE_ATTRIBUTE_DIRECTORY) != 0) == directory
                && (directory || Files.isRegularFile(path, NOFOLLOW)), "Unsafe Windows native file or directory type");
        AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, NOFOLLOW);
        if (view == null) throw new IOException("Windows native paths require a filesystem with ACL support");
        return view;
    }
}
