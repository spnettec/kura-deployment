/*******************************************************************************
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.core.deployment.download;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Orders publication of a SystemUpdate and its verifier within the local deployment store. */
public final class SystemUpdatePublication implements AutoCloseable {

    public static final String VERIFIER_SUFFIX = "_verifier.sh";
    private static final int MAX_RECEIPT = 8192;
    private static final String PREPARED = "PREPARED";
    private static final String COMMITTED = "COMMITTED";
    private static final String RETIRING = "RETIRING";
    private static final String RETIRED = "RETIRED";
    private static final Set<Path> LOCAL_LOCKS = ConcurrentHashMap.newKeySet();
    private static final Set<String> FIELDS = Set.of("schema", "id", "job", "phase", "script", "scriptSha256",
            "scriptFileKey", "verifierSha256", "verifierFileKey", "oldScript", "oldVerifier", "oldScriptSha256",
            "oldVerifierSha256");

    private final Path directory;
    private final String filename;
    private final Path receipt;
    private final Path verifier;
    private final Path lockPath;
    private final FileChannel channel;
    private final FileLock lock;

    private SystemUpdatePublication(Path verificationDirectory, String filename) throws IOException {
        Path name = Path.of(filename);
        if (name.isAbsolute() || name.getNameCount() != 1 || !name.toString().equals(filename)
                || !filename.endsWith(".sh")) {
            throw new IOException("Invalid SystemUpdate publication name");
        }
        this.directory = verificationDirectory.toRealPath();
        this.filename = filename;
        this.verifier = this.directory.resolve(filename + VERIFIER_SUFFIX);
        String slot = HexFormat.of().formatHex(sha256().digest(filename.getBytes(StandardCharsets.UTF_8)));
        this.receipt = this.directory.resolve(".publication-" + slot + ".properties");
        this.lockPath = this.directory.resolve(".publication-" + slot + ".lock");
        if (!LOCAL_LOCKS.add(this.lockPath)) {
            throw new IOException("SystemUpdate publication is busy");
        }
        FileChannel opened = null;
        try {
            DownloadFileUtilities.existsAsRegularFile(this.lockPath);
            opened = FileChannel.open(this.lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
            this.lock = opened.tryLock();
            if (this.lock == null) {
                throw new IOException("SystemUpdate publication is busy");
            }
            this.channel = opened;
        } catch (OverlappingFileLockException e) {
            closeUnacquired(opened, e);
            throw new IOException("SystemUpdate publication is busy", e);
        } catch (IOException | RuntimeException e) {
            closeUnacquired(opened, e);
            throw e;
        }
    }

    private void closeUnacquired(FileChannel opened, Exception cause) {
        try {
            if (opened != null) {
                opened.close();
            }
        } catch (IOException closing) {
            cause.addSuppressed(closing);
        } finally {
            LOCAL_LOCKS.remove(this.lockPath);
        }
    }

    public static SystemUpdatePublication open(Path verificationDirectory, String filename) throws IOException {
        return new SystemUpdatePublication(verificationDirectory, filename);
    }

    public static SystemUpdatePublication openVerifier(Path path) throws IOException {
        String name = path.getFileName().toString();
        if (!name.endsWith(".sh" + VERIFIER_SUFFIX)) {
            return null; // Verifiers installed before the paired publication contract.
        }
        return open(path.getParent(), name.substring(0, name.length() - VERIFIER_SUFFIX.length()));
    }

    /** A receipt-less legacy update retains its existing behavior. */
    public void requirePublished(Path script) throws IOException {
        Properties properties = read();
        if (properties != null) {
            requireScript(properties, script);
            requirePublished(properties, script);
        }
    }

    public boolean isAvailable(Path script) throws IOException {
        Properties properties = read();
        if (properties == null) {
            return DownloadFileUtilities.existsAsRegularFile(script);
        }
        requireScript(properties, script);
        if (RETIRED.equals(properties.getProperty("phase"))) {
            return false;
        }
        requirePublished(properties, script);
        return true;
    }

    public void requireVerifier() throws IOException {
        Properties properties = read();
        if (properties != null) {
            Path script = parseScript(properties);
            requireScript(properties, script);
            requirePublished(properties, script);
        }
    }

    public void requireUnpaired(Path script) throws IOException {
        Properties properties = read();
        if (properties != null) {
            requireScript(properties, script);
            throw new IOException("A paired SystemUpdate cannot be replaced by an unpaired download");
        }
    }

    public void requireNewDownload(Path script, long job) throws IOException {
        Properties previous = read();
        if (previous != null) {
            requireScript(previous, script);
            if (PREPARED.equals(previous.getProperty("phase"))) {
                requirePublished(previous, script);
                throw new IOException("Original SystemUpdate publication reconciled; no replacement was attempted");
            }
            if (RETIRING.equals(previous.getProperty("phase"))) {
                throw new IOException("SystemUpdate retirement is unresolved; retain the original receipt");
            }
            if (Long.toString(job).equals(previous.getProperty("job"))) {
                throw new IOException("SystemUpdate job already has a publication receipt");
            }
        }
    }

    public void publish(Path script, Path stagedScript, Path verifier, Path stagedVerifier, long job) throws IOException {
        prepare(script, stagedScript, verifier, stagedVerifier, job);
        // The durable intent fences both readers before either public path is changed.
        replace(stagedVerifier, verifier);
        replace(stagedScript, script);
        requirePublished(script);
    }

    void prepare(Path script, Path stagedScript, Path verifier, Path stagedVerifier, long job) throws IOException {
        if (!this.verifier.equals(verifier)) {
            throw new IOException("SystemUpdate verifier path differs from its publication slot");
        }
        requireNewDownload(script, job);

        Properties intent = new Properties();
        intent.setProperty("schema", "1");
        intent.setProperty("id", UUID.randomUUID().toString());
        intent.setProperty("job", Long.toString(job));
        intent.setProperty("phase", PREPARED);
        intent.setProperty("script", script.toString());
        remember(intent, "script", stagedScript);
        remember(intent, "verifier", stagedVerifier);
        saveOriginal(intent, "oldScript", script);
        saveOriginal(intent, "oldVerifier", verifier);
        write(intent);
    }

    private void requirePublished(Properties row, Path script) throws IOException {
        boolean reconcile = PREPARED.equals(row.getProperty("phase"));
        if ((!reconcile && !COMMITTED.equals(row.getProperty("phase")))
                || !exact(row, "script", script, reconcile) || !exact(row, "verifier", this.verifier, reconcile)) {
            throw new IOException("SystemUpdate publication is unresolved; retain its original receipt and files");
        }
        if (reconcile) {
            // A crash after both renames can be reconciled by observation. Never replay a rename.
            row.setProperty("phase", COMMITTED);
            write(row);
            deleteBackup(script, row.getProperty("oldScript"));
            deleteBackup(this.verifier, row.getProperty("oldVerifier"));
        }
    }

    public boolean retire(Path script) throws IOException {
        Properties row = read();
        if (row == null) {
            return Files.deleteIfExists(script);
        }
        requireScript(row, script);
        String phase = row.getProperty("phase");
        if (RETIRED.equals(phase)) {
            return false;
        }
        if (RETIRING.equals(phase)) {
            if (DownloadFileUtilities.existsAsRegularFile(script)
                    || DownloadFileUtilities.existsAsRegularFile(this.verifier)) {
                throw new IOException("SystemUpdate retirement is unresolved; retain the original receipt");
            }
            row.setProperty("phase", RETIRED);
            write(row);
            return false;
        }
        if (PREPARED.equals(phase)) {
            requirePublished(row, script);
        }
        boolean hasVerifier = DownloadFileUtilities.existsAsRegularFile(this.verifier);
        if (!exact(row, "script", script, false) || (hasVerifier && !exact(row, "verifier", this.verifier, false))) {
            throw new IOException("SystemUpdate artifacts differ from the retirement receipt");
        }
        row.setProperty("phase", RETIRING);
        write(row);
        if (hasVerifier) {
            Files.delete(this.verifier);
            syncDirectory(this.verifier.getParent());
        }
        Files.delete(script);
        syncDirectory(script.getParent());
        row.setProperty("phase", RETIRED);
        write(row);
        return true;
    }

    private static void deleteBackup(Path artifact, String name) {
        if (!name.isEmpty()) {
            try {
                Files.deleteIfExists(artifact.resolveSibling(name));
            } catch (IOException e) {
                // The committed receipt remains authoritative; keep the preimage if cleanup fails.
            }
        }
    }

    private static void saveOriginal(Properties row, String key, Path artifact) throws IOException {
        if (!DownloadFileUtilities.existsAsRegularFile(artifact)) {
            row.setProperty(key, "");
            row.setProperty(key + "Sha256", "");
            return;
        }
        Path link = artifact.resolveSibling(".publication-original-" + UUID.randomUUID());
        Files.createLink(link, artifact);
        syncDirectory(artifact.getParent());
        row.setProperty(key, link.getFileName().toString());
        row.setProperty(key + "Sha256", hash(link));
    }

    private void requireScript(Properties row, Path script) throws IOException {
        if (!script.isAbsolute() || !this.filename.equals(script.getFileName().toString())
                || !script.equals(script.normalize()) || !script.equals(parseScript(row))) {
            throw new IOException("SystemUpdate script differs from its original publication");
        }
    }

    private static Path parseScript(Properties row) throws IOException {
        try {
            return Path.of(row.getProperty("script"));
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid SystemUpdate script path in the publication receipt", e);
        }
    }

    private Properties read() throws IOException {
        if (!DownloadFileUtilities.existsAsRegularFile(this.receipt)) {
            return null;
        }
        Properties row = new Properties();
        try (var stream = Files.newInputStream(this.receipt, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = stream.readNBytes(MAX_RECEIPT + 1);
            if (bytes.length > MAX_RECEIPT) {
                throw new IOException("SystemUpdate publication receipt is too large");
            }
            row.load(new ByteArrayInputStream(bytes));
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid SystemUpdate publication receipt", e);
        }
        if (!row.stringPropertyNames().equals(FIELDS) || !"1".equals(row.getProperty("schema"))
                || !Set.of(PREPARED, COMMITTED, RETIRING, RETIRED).contains(row.getProperty("phase"))
                || !row.getProperty("id").matches("[0-9a-f-]{36}")
                || !row.getProperty("job").matches("-?[0-9]{1,19}")
                || !row.getProperty("scriptSha256").matches("[0-9a-f]{64}")
                || !row.getProperty("verifierSha256").matches("[0-9a-f]{64}")
                || !validBackup(row, "oldScript") || !validBackup(row, "oldVerifier")) {
            throw new IOException("Invalid SystemUpdate publication receipt");
        }
        return row;
    }

    private static boolean validBackup(Properties row, String key) {
        String name = row.getProperty(key);
        String digest = row.getProperty(key + "Sha256");
        return name.isEmpty() ? digest.isEmpty()
                : name.matches("\\.publication-original-[0-9a-f-]{36}") && digest.matches("[0-9a-f]{64}");
    }

    private void write(Properties row) throws IOException {
        var bytes = new ByteArrayOutputStream();
        row.store(bytes, "SystemUpdate publication");
        if (bytes.size() > MAX_RECEIPT) {
            throw new IOException("SystemUpdate publication receipt is too large");
        }
        Path temp = Files.createTempFile(this.directory, ".publication-", ".partial");
        try {
            try (FileChannel writer = FileChannel.open(temp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer contents = ByteBuffer.wrap(bytes.toByteArray());
                while (contents.hasRemaining()) {
                    writer.write(contents);
                }
                writer.force(true);
            }
            replace(temp, this.receipt);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void replace(Path source, Path target) throws IOException {
        DownloadFileUtilities.existsAsRegularFile(target);
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        syncDirectory(target.getParent());
    }

    private static void syncDirectory(Path directory) throws IOException {
        try (FileChannel descriptor = FileChannel.open(directory, StandardOpenOption.READ)) {
            descriptor.force(true);
        }
    }

    private static void remember(Properties row, String key, Path path) throws IOException {
        var identity = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!identity.isRegularFile() || identity.fileKey() == null) {
            throw new IOException("SystemUpdate requires a stable staged file identity");
        }
        row.setProperty(key + "Sha256", hash(path));
        row.setProperty(key + "FileKey", identity.fileKey().toString());
    }

    private static boolean exact(Properties row, String key, Path path, boolean identityRequired) throws IOException {
        if (!DownloadFileUtilities.existsAsRegularFile(path)) {
            return false;
        }
        if (identityRequired) {
            Object identity = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
            if (identity == null || !identity.toString().equals(row.getProperty(key + "FileKey"))) {
                return false;
            }
        }
        return row.getProperty(key + "Sha256").equals(hash(path));
    }

    private static String hash(Path path) throws IOException {
        MessageDigest digest = sha256();
        try (var input = new DigestInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), digest)) {
            input.transferTo(java.io.OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public void close() throws IOException {
        try {
            try {
                this.lock.close();
            } finally {
                this.channel.close();
            }
        } finally {
            LOCAL_LOCKS.remove(this.lockPath);
        }
    }
}
