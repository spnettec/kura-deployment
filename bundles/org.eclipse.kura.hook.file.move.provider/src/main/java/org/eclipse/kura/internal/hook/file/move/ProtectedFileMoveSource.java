/*******************************************************************************
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.internal.hook.file.move;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Persists and recovers the Main-owned leg of an already committed protected MOVE. */
public final class ProtectedFileMoveSource implements AutoCloseable {

    private static final Path STORE = Path.of("/opt/eclipse/kura/data/filemove-source");
    private static final Path PROOFS = Path.of("/opt/eclipse/kura-filemove-source-receipts");
    private static final Path DESTINATIONS = Path.of("/opt/eclipse/kura-deployment-files");
    private static final Path MACHINE_ID = Path.of("/etc/machine-id");
    private static final Pattern USER = Pattern.compile("(?m)^Uid:[ \\t]+([1-9][0-9]*)(?:[ \\t]+\\1){3}[ \\t]*$");
    private static final int MAX_INTENT = 8192;
    private static final int MAX_PROOF = 512;
    private static final Set<String> FIELDS = Set.of("job", "source", "device", "inode", "size", "mtime",
            "nonce", "root", "sha256");
    private static final String PROOF_VERSION = "MOVE-TARGET1";

    private final Path directory;
    private final String job;
    private final int uid;
    private final FileChannel channel;
    private final FileLock lock;
    private Properties intent;
    private String proof;

    private ProtectedFileMoveSource(long jobId, boolean createStore) throws IOException {
        this.job = Long.toString(jobId);
        var user = USER.matcher(Files.readString(Path.of("/proc/self/status")));
        if (!user.find()) {
            throw new IOException("Protected MOVE source requires the non-Root deployment owner");
        }
        this.uid = Integer.parseInt(user.group(1));
        if (createStore) {
            try {
                Files.createDirectory(STORE,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (java.nio.file.FileAlreadyExistsException e) {
                // The same deployment owner may have created the shared store.
            }
        }
        requirePrivate(STORE, true);
        this.directory = STORE.toRealPath();
        if (createStore) {
            sync(this.directory.getParent());
        }
        Path name = file(".lock");
        this.channel = FileChannel.open(name, Set.of(CREATE, WRITE, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        boolean locked = false;
        try {
            requirePrivate(name, false);
            this.lock = this.channel.tryLock();
            if (this.lock == null) {
                throw new IOException("The original MOVE source is busy");
            }
            locked = true;
        } catch (OverlappingFileLockException e) {
            throw new IOException("The original MOVE source is busy", e);
        } finally {
            if (!locked) {
                this.channel.close();
            }
        }
    }

    static ProtectedFileMoveSource begin(long job, Path source, long expectedSize) throws IOException {
        var result = new ProtectedFileMoveSource(job, true);
        boolean opened = false;
        try {
            if (!Files.notExists(result.file(".intent"), NOFOLLOW_LINKS)) {
                throw new OriginalMoveExistsException();
            }
            Path path = source.getParent().toRealPath().resolve(source.getFileName());
            SourceIdentity before = attributes(path, result.uid);
            if (before.size() != expectedSize) {
                throw new IOException("Original MOVE source size differs");
            }
            var intent = new Properties();
            intent.setProperty("job", result.job);
            intent.setProperty("source", path.toString());
            intent.setProperty("device", before.device());
            intent.setProperty("inode", before.inode());
            intent.setProperty("size", Long.toString(before.size()));
            intent.setProperty("mtime", before.mtime());
            intent.setProperty("root", rootIdentity());
            intent.setProperty("nonce", UUID.randomUUID().toString());
            intent.setProperty("sha256", hash(path));
            if (!before.equals(attributes(path, result.uid))) {
                throw new IOException("Original MOVE source changed during observation");
            }
            var document = new ByteArrayOutputStream();
            intent.store(document, "Protected FileMove source");
            byte[] bytes = document.toByteArray();
            if (bytes.length > MAX_INTENT) {
                throw new IOException("Original MOVE source document is too large");
            }
            result.persist(result.file(".intent"), bytes);
            result.intent = intent;
            result.proof = HexFormat.of().formatHex(digest().digest(bytes));
            opened = true;
            return result;
        } finally {
            if (!opened) {
                result.close();
            }
        }
    }

    String proof() {
        return this.proof;
    }

    Path source() {
        return Path.of(this.intent.getProperty("source"));
    }

    private Path file(String suffix) {
        return this.directory.resolve(this.job + suffix);
    }

    private static String rootIdentity() throws IOException {
        requireRoot(MACHINE_ID, false);
        var root = Files.readAttributes(Path.of("/"), "unix:dev,ino", NOFOLLOW_LINKS);
        return root.get("dev") + ":" + root.get("ino") + ":" + hash(MACHINE_ID);
    }

    private static void requireRoot(Path path, boolean directory) throws IOException {
        if (path.getParent() != null) {
            requireRoot(path.getParent(), true);
        }
        var metadata = Files.readAttributes(path, "unix:uid,gid,nlink,mode", NOFOLLOW_LINKS);
        int mode = (int) metadata.get("mode");
        if ((int) metadata.get("uid") != 0 || (int) metadata.get("gid") != 0 || (mode & 07022) != 0
                || (mode & 0170000) != (directory ? 0040000 : 0100000)
                || (!directory && (int) metadata.get("nlink") != 1)) {
            throw new IOException("Protected MOVE Root receipt path is untrusted");
        }
    }

    private void requirePrivate(Path path, boolean directory) throws IOException {
        var metadata = Files.readAttributes(path, "unix:uid,mode,nlink", NOFOLLOW_LINKS);
        int mode = (int) metadata.get("mode");
        if ((int) metadata.get("uid") != this.uid || (mode & 0177777) != (directory ? 0040700 : 0100600)
                || (!directory && (int) metadata.get("nlink") != 1)) {
            throw new IOException("Protected MOVE source state is not owned by its deployment owner");
        }
    }

    private void persist(Path destination, byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(this.directory, ".source-", ".pending",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------"));
            try (var output = FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    output.write(buffer);
                }
                output.force(true);
            }
            if (!Files.notExists(destination, NOFOLLOW_LINKS)) {
                throw new IOException("Original MOVE source state already exists");
            }
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
            sync(this.directory);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void load() throws IOException {
        Path path = file(".intent");
        requirePrivate(path, false);
        byte[] bytes = bounded(path, MAX_INTENT);
        var row = new Properties();
        try {
            row.load(new ByteArrayInputStream(bytes));
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid protected MOVE source state", e);
        }
        if (!row.stringPropertyNames().equals(FIELDS) || !this.job.equals(row.getProperty("job"))
                || !rootIdentity().equals(row.getProperty("root"))
                || !row.getProperty("sha256").matches("[0-9a-f]{64}")
                || !UUID.fromString(row.getProperty("nonce")).toString().equals(row.getProperty("nonce"))) {
            throw new IOException("Protected MOVE source is not bound to this original Root and job");
        }
        this.intent = row;
        this.proof = HexFormat.of().formatHex(digest().digest(bytes));
    }

    private byte[] completion() {
        return ("MOVE-SOURCE1\n" + this.job + "\n" + this.proof + "\n").getBytes(US_ASCII);
    }

    private boolean marker(String suffix) throws IOException {
        Path path = file(suffix);
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            return false;
        }
        requirePrivate(path, false);
        if (!MessageDigest.isEqual(bounded(path, MAX_PROOF), completion())) {
            throw new IOException("Protected MOVE source marker differs from its original proof");
        }
        return true;
    }

    private void requireDestination() throws IOException {
        Path path = PROOFS.resolve(this.job + ".receipt");
        requireRoot(path, false);
        String[] lines = new String(bounded(path, MAX_PROOF), US_ASCII).split("\n", -1);
        String sha = this.intent.getProperty("sha256");
        if (lines.length != 9 || !PROOF_VERSION.equals(lines[0]) || !this.job.equals(lines[1])
                || !this.proof.equals(lines[2]) || !sha.equals(lines[3]) || !rootIdentity().equals(lines[4])
                || !lines[5].matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") || !lines[8].isEmpty()) {
            throw new IOException("Protected MOVE destination has no exact original publication receipt");
        }
        Path target = DESTINATIONS.resolve(lines[5]);
        requireRoot(target, false);
        var before = Files.readAttributes(target, "unix:dev,ino,size,lastModifiedTime", NOFOLLOW_LINKS);
        if (!lines[6].equals(before.get("dev").toString()) || !lines[7].equals(before.get("ino").toString())
                || !this.intent.getProperty("size").equals(before.get("size").toString())
                || !sha.equals(hash(target))
                || !before.equals(Files.readAttributes(target, "unix:dev,ino,size,lastModifiedTime", NOFOLLOW_LINKS))) {
            throw new IOException("Protected MOVE destination changed since its original publication");
        }
    }

    void finish() throws IOException {
        Path source = source();
        if (!source.isAbsolute() || source.getParent() == null || !source.equals(source.normalize())
                || !source.getParent().equals(source.getParent().toRealPath())) {
            throw new IOException("Protected MOVE source no longer has its original canonical directory");
        }
        SourceIdentity original = new SourceIdentity(this.intent.getProperty("device"),
                this.intent.getProperty("inode"), Long.parseLong(this.intent.getProperty("size")),
                this.intent.getProperty("mtime"));
        Path holding = source.resolveSibling(".kura-filemove-" + this.intent.getProperty("nonce"));
        Path held = holding.resolve("source");
        if (marker(".done")) {
            cleanupHolding(holding);
            return;
        }
        requireDestination();
        boolean unlinking = marker(".unlinking");
        if (Files.notExists(held, NOFOLLOW_LINKS) && !unlinking) {
            requireOriginal(source, original);
            if (Files.notExists(holding, NOFOLLOW_LINKS)) {
                Files.createDirectory(holding,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            }
            requirePrivate(holding, true);
            // A rename claims an inode before deciding whether it is the one to delete.
            Files.move(source, held, StandardCopyOption.ATOMIC_MOVE);
            sync(source.getParent());
            sync(holding);
            try {
                requireOriginal(held, original);
            } catch (IOException e) {
                // If a replacement slipped in during rename, preserve it at either path.
                Files.createLink(source, held);
                Files.delete(held);
                sync(source.getParent());
                throw e;
            }
        }
        if (!Files.notExists(held, NOFOLLOW_LINKS)) {
            requirePrivate(holding, true);
            requireOriginal(held, original);
            if (!unlinking) {
                persist(file(".unlinking"), completion());
            }
            Files.delete(held);
            sync(holding);
        } else if (sameIdentity(source, original)) {
            throw new IOException("Protected MOVE original source is still present");
        }
        sync(source.getParent());
        persist(file(".done"), completion());
        cleanupHolding(holding);
    }

    private void cleanupHolding(Path holding) throws IOException {
        if (!Files.notExists(holding, NOFOLLOW_LINKS)) {
            requirePrivate(holding, true);
            Files.delete(holding);
            sync(holding.getParent());
        }
    }

    private boolean sameIdentity(Path source, SourceIdentity original) throws IOException {
        return !Files.notExists(source, NOFOLLOW_LINKS) && original.equals(attributes(source, this.uid));
    }

    private void requireOriginal(Path source, SourceIdentity original) throws IOException {
        if (!sameIdentity(source, original) || !this.intent.getProperty("sha256").equals(hash(source))
                || !sameIdentity(source, original)) {
            throw new IOException("Protected MOVE source differs from its original inode or digest");
        }
    }

    private static SourceIdentity attributes(Path path, int uid) throws IOException {
        var metadata = Files.readAttributes(path, "unix:dev,ino,uid,mode,nlink,size,lastModifiedTime", NOFOLLOW_LINKS);
        if ((int) metadata.get("uid") != uid || ((int) metadata.get("mode") & 0170000) != 0100000
                || (int) metadata.get("nlink") != 1) {
            throw new IOException("Protected MOVE source is not a regular file solely owned by the deployment user");
        }
        return new SourceIdentity(metadata.get("dev").toString(), metadata.get("ino").toString(),
                (long) metadata.get("size"), metadata.get("lastModifiedTime").toString());
    }

    private static byte[] bounded(Path path, int max) throws IOException {
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] contents = input.readNBytes(max + 1);
            if (contents.length > max) {
                throw new IOException("Protected MOVE source evidence exceeds its limit");
            }
            return contents;
        }
    }

    private static String hash(Path path) throws IOException {
        var digest = digest();
        try (var stream = new DigestInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), digest)) {
            stream.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void sync(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, READ)) {
            channel.force(true);
        }
    }

    @Override
    public void close() throws IOException {
        try {
            this.lock.close();
        } finally {
            this.channel.close();
        }
    }

    public static void main(String[] arguments) {
        try {
            if (arguments.length != 1) {
                throw new IllegalArgumentException("Expected the original protected MOVE job");
            }
            long job = Long.parseLong(arguments[0]);
            if (!Long.toString(job).equals(arguments[0])) {
                throw new IllegalArgumentException("Invalid original protected MOVE job");
            }
            try (var move = new ProtectedFileMoveSource(job, false)) {
                move.load();
                move.finish();
                System.out.println("SOURCE_REMOVED");
            }
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("Protected MOVE source recovery refused: " + e.getMessage());
            System.exit(1);
        }
    }

    private record SourceIdentity(String device, String inode, long size, String mtime) {
    }

    static final class OriginalMoveExistsException extends IOException {
        private static final long serialVersionUID = 1L;

        private OriginalMoveExistsException() {
            super("The original protected MOVE source intent already exists");
        }
    }
}
