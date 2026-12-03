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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.eclipse.kura.core.deployment.install.InstallImpl;

/** Orders publication of a SystemUpdate and its verifier within the local deployment store. */
public final class SystemUpdatePublication implements AutoCloseable {

    public static final String VERIFIER_SUFFIX = "_verifier.sh";
    private static final int MAX_RECEIPT = 8192;
    private static final String LEGACY = "undispatched";
    private static final String PREPARED = "PREPARED";
    private static final String COMMITTED = "COMMITTED";
    private static final String RETIRING = "RETIRING";
    private static final String RETIRED = "RETIRED";
    private static final String ROLLING_BACK = "ROLLING_BACK";
    private static final String ROLLED_BACK = "ROLLED_BACK";
    private static final Set<String> PHASES = Set.of(PREPARED, COMMITTED, RETIRING, RETIRED, ROLLING_BACK,
            ROLLED_BACK);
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

    private SystemUpdatePublication(Path verificationDirectory, String filename, boolean createLock) throws IOException {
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
            if (createLock) {
                opened = FileChannel.open(this.lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS);
            } else {
                opened = FileChannel.open(this.lockPath, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            }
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
        return new SystemUpdatePublication(verificationDirectory, filename, true);
    }

    /** Lock an existing publication for inspection without creating a slot. */
    public static SystemUpdatePublication openRecorded(Path verificationDirectory, String filename) throws IOException {
        return new SystemUpdatePublication(verificationDirectory, filename, false);
    }

    public static SystemUpdatePublication openVerifier(Path path) throws IOException {
        String name = path.getFileName().toString();
        if (!name.endsWith(".sh" + VERIFIER_SUFFIX)) {
            return null; // Verifiers installed before the paired publication contract.
        }
        return open(path.getParent(), name.substring(0, name.length() - VERIFIER_SUFFIX.length()));
    }

    /** Allows a receipt-less legacy artifact to be inspected without admitting its execution. */
    public void requirePublished(Path script) throws IOException {
        Properties properties = read();
        if (properties != null) {
            requireScript(properties, script);
            requirePublished(properties, script);
        } else {
            requireNoHistoricalDispatch();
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

    public SystemUpdateExecution admitExecution(Path script, long job) throws IOException {
        Properties row = requireCommittedExecution();
        requireScript(row, script);
        if (!Long.toString(job).equals(row.getProperty("job"))) {
            throw new IOException("SystemUpdate execution job differs from its original publication");
        }
        return execution(row, script);
    }

    public SystemUpdateExecution admitVerification() throws IOException {
        Properties row = requireCommittedExecution();
        if (!hasVerifier(row)) {
            throw new IOException("SystemUpdate was published without a verifier");
        }
        return execution(row, parseScript(row));
    }

    private Properties requireCommittedExecution() throws IOException {
        Properties row = read();
        if (row == null || !COMMITTED.equals(row.getProperty("phase"))) {
            throw new IOException("SystemUpdate execution requires an original committed publication");
        }
        return row;
    }

    private SystemUpdateExecution execution(Properties row, Path script) throws IOException {
        requireScript(row, script);
        requirePublished(row, script);
        return SystemUpdateExecution.open(this.directory, row.getProperty("id"), row.getProperty("job"), script,
                row.getProperty("scriptSha256"), row.getProperty("verifierSha256"), legacy(row));
    }

    boolean adoptLegacy(Path script, String id, long job) throws IOException {
        if (!script.isAbsolute() || !script.equals(script.normalize())
                || !script.getParent().toRealPath().equals(script.getParent())
                || !this.filename.equals(script.getFileName().toString())) {
            throw new IOException("Legacy SystemUpdate must use its original canonical staged path");
        }

        Properties current = read();
        if (current != null) {
            if (!legacy(current) || !COMMITTED.equals(current.getProperty("phase"))
                    || !id.equals(current.getProperty("id")) || !Long.toString(job).equals(current.getProperty("job"))) {
                throw new IOException("Existing SystemUpdate publication must retain its original receipt");
            }
            execution(current, script);
            return false;
        }

        requireNoHistoricalDispatch();
        Properties row = newReceipt(script, id, job, COMMITTED);
        row.setProperty("legacy", LEGACY);
        remember(row, "script", script);
        rememberVerifier(row, DownloadFileUtilities.existsAsRegularFile(this.verifier) ? this.verifier : null);
        recordMissingOriginal(row, "oldScript");
        recordMissingOriginal(row, "oldVerifier");
        execution(row, script).requireNoDispatchRecords();
        write(row);
        return true;
    }

    private void requireNoHistoricalDispatch() throws IOException {
        Path metadata = this.directory.getParent().resolve(this.filename
                + InstallImpl.PERSISTANCE_SUFFIX);
        if (!Files.notExists(metadata, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Historical SystemUpdate dispatch is unresolved; preserve its original documents");
        }
    }

    public void requireUnpaired(Path script) throws IOException {
        Properties properties = read();
        if (properties != null) {
            requireScript(properties, script);
            if (hasVerifier(properties)) {
                throw new IOException("A paired SystemUpdate cannot be replaced by an unpaired download");
            }
        }
        requireVerifierAbsent();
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
            if (rollbackPhase(previous.getProperty("phase"))) {
                throw new IOException("SystemUpdate rollback receipt holds this slot");
            }
            if (Long.toString(job).equals(previous.getProperty("job"))) {
                throw new IOException("SystemUpdate job already has a publication receipt");
            }
            requireExecutionSettled(previous);
        } else {
            requireNoHistoricalDispatch();
        }
    }

    public void publish(Path script, Path stagedScript, Path verifier, Path stagedVerifier, long job) throws IOException {
        prepare(script, stagedScript, verifier, stagedVerifier, job);
        // The durable intent fences both readers before either public path is changed.
        if (stagedVerifier != null) {
            replace(stagedVerifier, verifier);
        }
        replace(stagedScript, script);
        requirePublished(script);
    }

    void prepare(Path script, Path stagedScript, Path verifier, Path stagedVerifier, long job) throws IOException {
        if ((verifier == null) != (stagedVerifier == null)
                || (verifier != null && !this.verifier.equals(verifier))) {
            throw new IOException("SystemUpdate verifier path differs from its publication slot");
        }
        requireNewDownload(script, job);
        if (verifier == null) {
            requireUnpaired(script);
        }

        Properties intent = newReceipt(script, UUID.randomUUID().toString(), job, PREPARED);
        remember(intent, "script", stagedScript);
        rememberVerifier(intent, stagedVerifier);
        saveOriginal(intent, "oldScript", script);
        saveOriginal(intent, "oldVerifier", this.verifier);
        write(intent);
    }

    private static Properties newReceipt(Path script, String id, long job, String phase) {
        Properties receipt = new Properties();
        receipt.setProperty("schema", "1");
        receipt.setProperty("id", id);
        receipt.setProperty("job", Long.toString(job));
        receipt.setProperty("phase", phase);
        receipt.setProperty("script", script.toString());
        return receipt;
    }

    private static void rememberVerifier(Properties row, Path path) throws IOException {
        if (path == null) {
            row.setProperty("verifierSha256", "");
            row.setProperty("verifierFileKey", "");
        } else {
            remember(row, "verifier", path);
        }
    }

    private static boolean hasVerifier(Properties row) {
        return !row.getProperty("verifierSha256").isEmpty();
    }

    private static boolean legacy(Properties row) {
        return LEGACY.equals(row.getProperty("legacy"));
    }

    private void requireVerifierAbsent() throws IOException {
        if (!Files.notExists(this.verifier, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Single-file SystemUpdate has an unexpected verifier");
        }
    }

    private void requirePublished(Properties row, Path script) throws IOException {
        boolean reconcile = PREPARED.equals(row.getProperty("phase"));
        boolean paired = hasVerifier(row);
        if (!paired) {
            requireVerifierAbsent();
        }
        boolean identityRequired = reconcile || legacy(row);
        if ((!reconcile && !COMMITTED.equals(row.getProperty("phase")))
                || !exact(row, "script", script, identityRequired)
                || (paired && !exact(row, "verifier", this.verifier, identityRequired))) {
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
            requireNoHistoricalDispatch();
            return Files.deleteIfExists(script);
        }
        requireScript(row, script);
        String phase = row.getProperty("phase");
        if (rollbackPhase(phase)) {
            throw new IOException("SystemUpdate rollback receipt holds this slot");
        }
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
        requireExecutionSettled(row);
        if (!hasVerifier(row)) {
            requireVerifierAbsent();
        }
        boolean hasVerifier = DownloadFileUtilities.existsAsRegularFile(this.verifier);
        boolean preservedIdentity = legacy(row);
        if (!exact(row, "script", script, preservedIdentity)
                || (hasVerifier && !exact(row, "verifier", this.verifier, preservedIdentity))) {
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

    /** Restores local preimages under the original receipt. This does not admit either script for execution. */
    boolean restoreOriginal(String expectedId) throws IOException {
        Properties row = read();
        if (row == null || !row.getProperty("id").equals(expectedId)) {
            throw new IOException("SystemUpdate recovery receipt does not match");
        }
        Path script = parseScript(row);
        requireScript(row, script);
        if (!script.getParent().toRealPath().equals(script.getParent())) {
            throw new IOException("SystemUpdate recovery directory changed");
        }
        String phase = row.getProperty("phase");
        boolean prepared = PREPARED.equals(phase);
        if (!prepared && !rollbackPhase(phase)) {
            throw new IOException("SystemUpdate receipt is not awaiting recovery");
        }

        // Check both preimages and both visible paths before creating the recovery intent.
        Restoration primary = restoration(row, "script", "oldScript", script);
        boolean paired = hasVerifier(row);
        if (!paired) {
            requireVerifierAbsent();
        }
        Restoration secondary = paired ? restoration(row, "verifier", "oldVerifier", this.verifier) : null;
        if (prepared) {
            if (primary.needsRestore() && (!paired || secondary.needsRestore())) {
                throw new IOException("Both SystemUpdate artifacts already match the original publication");
            }
            String member = primary.needsRestore() ? "script"
                    : paired && secondary.needsRestore() ? "verifier" : "none";
            row.setProperty("rollbackMember", member);
            row.setProperty("phase", ROLLING_BACK);
            write(row);
        } else {
            requireRecoveryState(row, "script", primary);
            if (paired) {
                requireRecoveryState(row, "verifier", secondary);
            }
        }
        if (ROLLED_BACK.equals(phase)) {
            return false;
        }
        if (paired) {
            restoreMember(row, "verifier", "oldVerifier", this.verifier);
        }
        restoreMember(row, "script", "oldScript", script);
        row.setProperty("phase", ROLLED_BACK);
        write(row);
        return true;
    }

    private static boolean rollbackPhase(String phase) {
        return ROLLING_BACK.equals(phase) || ROLLED_BACK.equals(phase);
    }

    private void requireExecutionSettled(Properties row) throws IOException {
        SystemUpdateExecution.requireSettled(this.directory, row.getProperty("id"), row.getProperty("job"),
                hasVerifier(row));
    }

    private static void requireRecoveryState(Properties row, String key, Restoration member) throws IOException {
        boolean selected = key.equals(row.getProperty("rollbackMember"));
        boolean restored = ROLLED_BACK.equals(row.getProperty("phase"));
        if ((member.needsRestore() && (restored || !selected))
                || (selected && !member.needsRestore()
                        && !DownloadFileUtilities.existsAsRegularFile(member.abandoned()))) {
            throw new IOException("SystemUpdate rollback evidence changed");
        }
    }

    private static Restoration restoration(Properties row, String candidateKey, String originalKey, Path target)
            throws IOException {
        String original = row.getProperty(originalKey);
        Path backup = original.isEmpty() ? null : target.resolveSibling(original);
        if (backup != null && (!DownloadFileUtilities.existsAsRegularFile(backup)
                || !hash(backup).equals(row.getProperty(originalKey + "Sha256")))) {
            throw new IOException("SystemUpdate preimage does not match its receipt");
        }
        Path abandoned = target.resolveSibling(".publication-abandoned-" + row.getProperty("id") + "-" + candidateKey);
        if (DownloadFileUtilities.existsAsRegularFile(abandoned) && !exact(row, candidateKey, abandoned, true)) {
            throw new IOException("Preserved SystemUpdate candidate does not match its original receipt");
        }
        boolean exists = DownloadFileUtilities.existsAsRegularFile(target);
        if (backup == null ? !exists : exists && Files.isSameFile(backup, target)) {
            return new Restoration(backup, abandoned, false);
        }
        if (!exact(row, candidateKey, target, true)) {
            throw new IOException("Published SystemUpdate member is neither its original nor its recorded candidate");
        }
        return new Restoration(backup, abandoned, true);
    }

    private static void restoreMember(Properties row, String candidateKey, String originalKey, Path target)
            throws IOException {
        Restoration member = restoration(row, candidateKey, originalKey, target);
        if (!member.needsRestore()) {
            return;
        }
        if (!DownloadFileUtilities.existsAsRegularFile(member.abandoned())) {
            Files.createLink(member.abandoned(), target);
            syncDirectory(target.getParent());
        }
        if (member.backup() == null) {
            Files.delete(target);
            syncDirectory(target.getParent());
        } else {
            Path link = target.resolveSibling(".publication-restore-" + UUID.randomUUID());
            Files.createLink(link, member.backup());
            try {
                replace(link, target);
            } finally {
                Files.deleteIfExists(link);
            }
        }
    }

    private record Restoration(Path backup, Path abandoned, boolean needsRestore) {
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
            recordMissingOriginal(row, key);
            return;
        }
        Path link = artifact.resolveSibling(".publication-original-" + UUID.randomUUID());
        Files.createLink(link, artifact);
        syncDirectory(artifact.getParent());
        row.setProperty(key, link.getFileName().toString());
        row.setProperty(key + "Sha256", hash(link));
    }

    private static void recordMissingOriginal(Properties row, String key) {
        row.setProperty(key, "");
        row.setProperty(key + "Sha256", "");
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
        Set<String> names = new HashSet<>(row.stringPropertyNames());
        boolean memberPresent = names.remove("rollbackMember");
        boolean legacyPresent = names.remove("legacy");
        if (!names.equals(FIELDS) || !"1".equals(row.getProperty("schema"))
                || !PHASES.contains(row.getProperty("phase"))
                || memberPresent != rollbackPhase(row.getProperty("phase"))
                || (memberPresent && !Set.of("none", "script", "verifier").contains(row.getProperty("rollbackMember")))
                || !row.getProperty("id").matches("[0-9a-f-]{36}")
                || !row.getProperty("job").matches("-?[0-9]{1,19}")
                || !row.getProperty("scriptSha256").matches("[0-9a-f]{64}")
                || !validVerifier(row)
                || (legacyPresent && (!legacy(row)
                        || !Set.of(COMMITTED, RETIRING, RETIRED).contains(row.getProperty("phase"))
                        || !row.getProperty("oldScript").isEmpty() || !row.getProperty("oldVerifier").isEmpty()))
                || !validBackup(row, "oldScript") || !validBackup(row, "oldVerifier")) {
            throw new IOException("Invalid SystemUpdate publication receipt");
        }
        return row;
    }

    private static boolean validVerifier(Properties row) {
        return hasVerifier(row) ? row.getProperty("verifierSha256").matches("[0-9a-f]{64}")
                && !row.getProperty("verifierFileKey").isEmpty()
                : row.getProperty("verifierFileKey").isEmpty() && row.getProperty("oldVerifier").isEmpty()
                        && !"verifier".equals(row.getProperty("rollbackMember"));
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

    static void syncDirectory(Path directory) throws IOException {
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

    static String hash(Path path) throws IOException {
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
