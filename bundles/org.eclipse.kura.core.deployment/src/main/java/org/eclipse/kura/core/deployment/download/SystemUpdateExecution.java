/*******************************************************************************
 * Copyright (c) 2026 Eurotech and/or its affiliates and others
 *
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.core.deployment.download;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.eclipse.kura.internal.deployment.registry.CloudDeploymentReceipt.Outcome;

/** Local authority and dispatch records for a single committed SystemUpdate job. */
public final class SystemUpdateExecution {

    private static final Path PERMITS = Path.of("/opt/eclipse/kura-deployment-approvals");
    private static final Path MACHINE_ID = Path.of("/etc/machine-id");
    private static final Path SETPRIV = Path.of("/usr/bin/setpriv");
    private static final Path PROCESS_STATUS = Path.of("/proc/self/status");
    private static final Pattern ROOT_UID = Pattern.compile("(?m)^Uid:[ \\t]+0(?:[ \\t]+0){3}[ \\t]*$");
    private static final Pattern MAIN_UID = Pattern.compile("(?m)^Uid:[ \\t]+([1-9][0-9]*)(?:[ \\t]+\\1){3}[ \\t]*$");
    private static final int MAX_PERMIT = 8192;
    private static final String UPDATE = "update.sh";
    private static final String VERIFIER = "verify.sh";
    private static final Set<PosixFilePermission> PRIVATE = PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> APPROVAL = PosixFilePermissions.fromString("r--r--r--");
    private static final Set<PosixFilePermission> DIRECTORY = PosixFilePermissions.fromString("rwxr-xr-x");

    private final Path directory;
    private final Path permit;
    private final String id;
    private final String job;
    private final boolean verifierRequired;

    private SystemUpdateExecution(Path directory, Path permit, String id, String job, boolean verifierRequired) {
        this.directory = directory;
        this.permit = permit;
        this.id = id;
        this.job = job;
        this.verifierRequired = verifierRequired;
    }

    static SystemUpdateExecution open(Path directory, String id, String job, Path script, String updateHash,
            String verifierHash, boolean legacy) throws IOException {
        if (!MAIN_UID.matcher(Files.readString(PROCESS_STATUS)).find()) {
            throw new IOException("SystemUpdate requires a non-Root Main process");
        }
        requireTrusted(SETPRIV, false, true);
        Properties expected = binding(id, job, script, updateHash, verifierHash, legacy);
        Path permit = PERMITS.resolve(job);
        requireBinding(permit.resolve("authority"), expected);
        requireDigest(permit.resolve(UPDATE), updateHash, true);
        requireVerifierDigest(permit, verifierHash);
        return new SystemUpdateExecution(directory, permit, id, job, !verifierHash.isEmpty());
    }

    private static void requireBinding(Path manifest, Properties expected) throws IOException {
        requireTrusted(manifest, false, false);
        Properties actual = new Properties();
        try (var input = Files.newInputStream(manifest, NOFOLLOW_LINKS)) {
            byte[] contents = input.readNBytes(MAX_PERMIT + 1);
            if (contents.length > MAX_PERMIT) {
                throw new IOException("SystemUpdate execution authority exceeds the supported size");
            }
            actual.load(new ByteArrayInputStream(contents));
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid SystemUpdate execution authority", e);
        }
        if (!expected.equals(actual)) {
            throw new IOException("SystemUpdate execution authority differs from the original Root, receipt or files");
        }
    }

    public long jobId() {
        return Long.parseLong(this.job);
    }

    public boolean hasVerifier() {
        return this.verifierRequired;
    }

    public Outcome inspectResult() throws IOException {
        if (!validRecord(UPDATE, ".claim")) {
            return Outcome.ABSENT;
        }
        if (!validRecord(UPDATE, ".success")
                || (this.verifierRequired && (!validRecord(VERIFIER, ".claim") || !validRecord(VERIFIER, ".success")))) {
            return Outcome.UNKNOWN;
        }
        return Outcome.COMPLETED;
    }

    private boolean validRecord(String operation, String suffix) throws IOException {
        Path path = marker(operation, suffix);
        return DownloadFileUtilities.existsAsRegularFile(path) && Arrays.equals(record(), readRecord(path));
    }

    void requireNoDispatchRecords() throws IOException {
        for (String operation : new String[] { UPDATE, VERIFIER }) {
            if (!Files.notExists(marker(operation, ".claim"), NOFOLLOW_LINKS)
                    || !Files.notExists(marker(operation, ".success"), NOFOLLOW_LINKS)) {
                throw new IOException("Preserve the original SystemUpdate dispatch records during legacy migration");
            }
        }
    }

    public void requireUnclaimedUpdate() throws IOException {
        if (DownloadFileUtilities.existsAsRegularFile(marker(UPDATE, ".claim"))) {
            throw new IOException("SystemUpdate already has an original dispatch claim");
        }
    }

    public void runUpdate() throws IOException {
        run(UPDATE);
    }

    public boolean canVerify() throws IOException {
        Path result = marker(UPDATE, ".success");
        return this.verifierRequired && DownloadFileUtilities.existsAsRegularFile(marker(UPDATE, ".claim"))
                && DownloadFileUtilities.existsAsRegularFile(result)
                && Arrays.equals(record(), readRecord(result))
                && !DownloadFileUtilities.existsAsRegularFile(marker(VERIFIER, ".claim"));
    }

    public void runVerifier() throws IOException {
        if (!canVerify()) {
            throw new IOException("SystemUpdate verifier requires the original successful update and an unused claim");
        }
        run(VERIFIER);
    }

    static void requireSettled(Path directory, String id, String job, boolean verifierRequired) throws IOException {
        var dispatch = new SystemUpdateExecution(directory, null, id, job, verifierRequired);
        if (DownloadFileUtilities.existsAsRegularFile(dispatch.marker(UPDATE, ".claim"))) {
            Path verified = dispatch.marker(verifierRequired ? VERIFIER : UPDATE, ".success");
            if (!DownloadFileUtilities.existsAsRegularFile(verified)
                    || !Arrays.equals(dispatch.record(), readRecord(verified))) {
                throw new IOException("Preserve the original SystemUpdate dispatch and its unresolved records");
            }
        }
    }

    private void run(String operation) throws IOException {
        writeMarker(operation, ".claim");
        var launcher = new ProcessBuilder(SETPRIV.toString(), "--no-new-privs", "--ambient-caps=-all",
                "--inh-caps=-all", "--", this.permit.resolve(operation).toString());
        launcher.environment().clear();
        launcher.environment().put("PATH", "/usr/bin:/bin");
        launcher.redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()));
        launcher.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        launcher.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = launcher.start();
        try {
            if (process.waitFor() != 0) {
                throw new IOException("SystemUpdate script completion could not be confirmed");
            }
        } catch (InterruptedException e) {
            process.destroy();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the original SystemUpdate script", e);
        }
        writeMarker(operation, ".success");
    }

    private byte[] record() {
        return (this.id + "\n" + this.job + "\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] readRecord(Path marker) throws IOException {
        try (var input = Files.newInputStream(marker, NOFOLLOW_LINKS)) {
            return input.readNBytes(64);
        }
    }

    private Path marker(String operation, String suffix) {
        return this.directory.resolve(".execution-" + this.id + "-" + operation + suffix);
    }

    private void writeMarker(String operation, String suffix) throws IOException {
        writeNew(marker(operation, suffix), record(), PRIVATE);
        SystemUpdatePublication.syncDirectory(this.directory);
    }

    private static Properties binding(String id, String job, Path script, String updateHash, String verifierHash,
            boolean legacy)
            throws IOException {
        try {
            if (!UUID.fromString(id).toString().equals(id) || !Long.toString(Long.parseLong(job)).equals(job)
                    || (!script.isAbsolute() || !script.equals(script.normalize())
                            || !script.getFileName().toString().endsWith(".sh"))
                    || !updateHash.matches("[0-9a-f]{64}")
                    || (!verifierHash.isEmpty() && !verifierHash.matches("[0-9a-f]{64}"))) {
                throw new IllegalArgumentException("Invalid SystemUpdate execution binding");
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid SystemUpdate execution binding", e);
        }
        requireTrusted(MACHINE_ID, false, false);
        var root = Files.readAttributes(Path.of("/"), "unix:dev,ino", NOFOLLOW_LINKS);
        Properties result = new Properties();
        result.setProperty("schema", "1");
        result.setProperty("root", root.get("dev") + ":" + root.get("ino") + ":"
                + SystemUpdatePublication.hash(MACHINE_ID));
        result.setProperty("id", id);
        result.setProperty("job", job);
        result.setProperty("script", script.toString());
        result.setProperty("updateSha256", updateHash);
        result.setProperty("verifierSha256", verifierHash);
        if (legacy) {
            result.setProperty("legacy", "undispatched");
        }
        return result;
    }

    // The approval directory is readable by the dropped process within the read-only /opt/eclipse mount.
    private static void requireTrusted(Path path, boolean directory, boolean executable) throws IOException {
        if (path.getParent() != null) {
            requireTrusted(path.getParent(), true, false);
        }
        var attributes = Files.readAttributes(path, "unix:uid,mode,nlink", NOFOLLOW_LINKS);
        int mode = (Integer) attributes.get("mode");
        int type = directory ? 0040000 : 0100000;
        if ((Integer) attributes.get("uid") != 0 || (mode & 0170000) != type || (mode & 07022) != 0
                || (!directory && (Integer) attributes.get("nlink") != 1)
                || (executable && (mode & 0111) != 0111)) {
            throw new IOException("Untrusted SystemUpdate authority path: " + path);
        }
    }

    private static void requireDigest(Path path, String digest, boolean executable) throws IOException {
        requireTrusted(path, false, executable);
        if (!SystemUpdatePublication.hash(path).equals(digest)) {
            throw new IOException("SystemUpdate authority payload differs: " + path);
        }
    }

    private static void requireVerifierDigest(Path permit, String digest) throws IOException {
        Path verifier = permit.resolve(VERIFIER);
        if (!digest.isEmpty()) {
            requireDigest(verifier, digest, true);
        } else if (!Files.notExists(verifier, NOFOLLOW_LINKS)) {
            throw new IOException("Single-file SystemUpdate approval contains an unexpected verifier");
        }
    }

    private static void createTrustedDirectory(Path directory) throws IOException {
        if (Files.notExists(directory, NOFOLLOW_LINKS)) {
            requireTrusted(directory.getParent(), true, false);
            try {
                Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(DIRECTORY));
            } catch (FileAlreadyExistsException e) {
                // Another local administrator may have created the common parent.
            }
        }
        requireTrusted(directory, true, false);
        if (!Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS).equals(DIRECTORY)) {
            try (var entries = Files.list(directory)) {
                if (entries.findAny().isPresent()) {
                    throw new IOException("SystemUpdate approval directory is inaccessible to the reviewed script");
                }
            }
            Files.setPosixFilePermissions(directory, DIRECTORY);
            SystemUpdatePublication.syncDirectory(directory);
        }
        SystemUpdatePublication.syncDirectory(directory.getParent());
    }

    private static void publishExecutable(Path source, Path target, String digest) throws IOException {
        if (Files.notExists(target, NOFOLLOW_LINKS)) {
            requireDigest(source, digest, false);
            Path temporary = Files.createTempFile(target.getParent(), ".approved-", ".pending");
            try {
                Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING, NOFOLLOW_LINKS);
                try (FileChannel channel = FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS)) {
                    Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("r-xr-xr-x"));
                    channel.force(true);
                }
                requireDigest(temporary, digest, true);
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                SystemUpdatePublication.syncDirectory(target.getParent());
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        requireDigest(target, digest, true);
    }

    private static void writeNew(Path destination, byte[] bytes, Set<PosixFilePermission> permissions)
            throws IOException {
        try (FileChannel channel = FileChannel.open(destination, Set.of(CREATE_NEW, WRITE, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(permissions))) {
            Files.setPosixFilePermissions(destination, permissions);
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    private static String issue(String id, String job, Path script, Path update, String updateHash, Path verifier,
            String verifierHash, boolean legacy) throws IOException {
        if ((verifier == null) != verifierHash.isEmpty()) {
            throw new IOException("A reviewed verifier requires its original SHA-256");
        }
        Properties approved = binding(id, job, script, updateHash, verifierHash, legacy);
        createTrustedDirectory(PERMITS);
        Path permit = PERMITS.resolve(job);
        createTrustedDirectory(permit);
        Path authority = permit.resolve("authority");
        if (checkIssued(authority, approved)) {
            return "ALREADY_APPROVED";
        }
        Path lock = permit.resolve(".issuance.lock");
        try (var channel = FileChannel.open(lock, Set.of(CREATE, WRITE, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PRIVATE)); var held = channel.lock()) {
            requireTrusted(lock, false, false);
            if (checkIssued(authority, approved)) {
                return "ALREADY_APPROVED";
            }
            Path intent = permit.resolve(".intent");
            boolean resumed = !Files.notExists(intent, NOFOLLOW_LINKS);
            if (resumed) {
                requireBinding(intent, approved);
            } else {
                requireDigest(update, updateHash, false);
                if (verifier != null) {
                    requireDigest(verifier, verifierHash, false);
                }
                publishIntent(intent, approved);
            }
            publishExecutable(update, permit.resolve(UPDATE), updateHash);
            if (verifier != null) {
                publishExecutable(verifier, permit.resolve(VERIFIER), verifierHash);
            }
            requireVerifierDigest(permit, verifierHash);
            Files.move(intent, authority, StandardCopyOption.ATOMIC_MOVE);
            SystemUpdatePublication.syncDirectory(permit);
            return resumed ? "RESUMED" : "APPROVED";
        }
    }

    private static boolean checkIssued(Path authority, Properties expected) throws IOException {
        if (Files.notExists(authority, NOFOLLOW_LINKS)) {
            return false;
        }
        requireBinding(authority, expected);
        requireDigest(authority.resolveSibling(UPDATE), expected.getProperty("updateSha256"), true);
        requireVerifierDigest(authority.getParent(), expected.getProperty("verifierSha256"));
        return true;
    }

    private static void publishIntent(Path intent, Properties approved) throws IOException {
        var bytes = new ByteArrayOutputStream();
        approved.store(bytes, "SystemUpdate execution authority");
        if (bytes.size() > MAX_PERMIT) {
            throw new IOException("SystemUpdate execution authority exceeds the supported size");
        }
        Path temporary = intent.resolveSibling(".authority-" + UUID.randomUUID());
        try {
            writeNew(temporary, bytes.toByteArray(), APPROVAL);
            requireBinding(temporary, approved);
            Files.move(temporary, intent, StandardCopyOption.ATOMIC_MOVE);
            SystemUpdatePublication.syncDirectory(intent.getParent());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public static void main(String[] arguments) {
        try {
            boolean legacy = arguments.length > 0 && "--adopt-undispatched".equals(arguments[0]);
            int first = legacy ? 1 : 0;
            int length = arguments.length - first;
            if (length != 5 && length != 7) {
                throw new IllegalArgumentException("Expected optional --adopt-undispatched, receipt UUID, "
                        + "original job ID, absolute staged path, reviewed update path and SHA-256, "
                        + "and, if paired, reviewed verifier path and SHA-256");
            }
            if (!ROOT_UID.matcher(Files.readString(PROCESS_STATUS)).find()) {
                throw new IOException("SystemUpdate execution approval requires local UID 0");
            }
            System.out.println(issue(arguments[first], arguments[first + 1], Path.of(arguments[first + 2]),
                    absoluteSource(arguments[first + 3]), arguments[first + 4],
                    length == 7 ? absoluteSource(arguments[first + 5]) : null,
                    length == 7 ? arguments[first + 6] : "", legacy));
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("SystemUpdate execution approval refused: " + e.getMessage());
            System.exit(1);
        }
    }

    private static Path absoluteSource(String value) throws IOException {
        Path path = Path.of(value);
        if (!path.isAbsolute() || !path.equals(path.normalize())) {
            throw new IOException("Reviewed source paths must be absolute and normalized");
        }
        return path;
    }
}
