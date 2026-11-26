/*******************************************************************************
 * Copyright (c) 2026 Contributors to the Eclipse Foundation
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 available at
 * https://www.eclipse.org/legal/epl-2.0/
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.internal.deployment.registry;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Properties;

/** The original pair of staged files, after DeploymentAdmin has returned. Called under the registry lock. */
final class ArchivePublication {
    private ArchivePublication() {
    }

    static Path receipt(Path registry) {
        return registry.resolveSibling("." + registry.getFileName() + ".publication");
    }

    static String key(Path path) throws IOException {
        return Objects.requireNonNull(Files.readAttributes(path, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS).fileKey()).toString();
    }

    static String identity(Path file) throws IOException {
        BasicFileAttributes attr;
        try {
            attr = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return "absent";
        }
        if (!attr.isRegularFile()) {
            throw new IOException("Expected regular deployment publication file: " + file);
        }
        MessageDigest digest = sha256();
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[32768];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        var unix = Files.readAttributes(file, "unix:uid,gid,mode,nlink", LinkOption.NOFOLLOW_LINKS);
        return attr.fileKey() + "/" + attr.size() + "/" + attr.lastModifiedTime() + "/" + unix.get("uid") + "/"
                + unix.get("gid") + "/" + unix.get("mode") + "/" + unix.get("nlink") + "/"
                + HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    static void prepare(Path registry, Path archive, Path stagedRegistry, Path stagedArchive) throws IOException {
        prepare(registry, archive, stagedRegistry, stagedArchive, null);
    }

    static boolean returned(Properties record) {
        return record != null && CloudDeploymentReceipt.INSTALL.equals(record.getProperty("format"))
                && "returned".equals(record.getProperty("phase"));
    }

    static void prepare(Path registry, Path archive, Path stagedRegistry, Path stagedArchive, Properties job)
            throws IOException {
        Path directory = archive.toAbsolutePath().getParent().toRealPath();
        Properties record = new Properties();
        if (job == null) {
            record.setProperty("format", "1");
        } else {
            record.putAll(job);
            record.setProperty("phase", "returned");
        }
        record.setProperty("root", key(registry.getRoot()));
        record.setProperty("registry", registry.toString());
        record.setProperty("registryDirectory", key(registry.getParent()));
        record.setProperty("packages", directory.toString());
        record.setProperty("packagesDirectory", key(directory));
        record.setProperty("archive", archive.getFileName().toString());
        record.setProperty("stagedArchive", stagedArchive.getFileName().toString());
        record.setProperty("stagedRegistry", stagedRegistry.getFileName().toString());
        record.setProperty("previousArchive", identity(archive));
        record.setProperty("previousRegistry", identity(registry));
        record.setProperty("nextArchive", identity(stagedArchive));
        record.setProperty("nextRegistry", identity(stagedRegistry));
        sync(directory);
        Path marker = receipt(registry);
        Path temp = Files.createTempFile(registry.getParent(), ".dpa-publication-", ".tmp");
        try {
            try (var out = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                record.store(Channels.newOutputStream(out), null);
                out.force(true);
            }
            if (job != null && Files.size(temp) > 65536) {
                throw new IOException("Oversized cloud install publication receipt");
            }
            Files.move(temp, marker, StandardCopyOption.ATOMIC_MOVE);
            sync(registry.getParent());
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static void recover(Path registry, Path packages) throws IOException {
        recover(registry, packages, null);
    }

    static void recover(Path registry, Path packages, String expectedReceipt) throws IOException {
        Path marker = receipt(registry);
        if (Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
            if (expectedReceipt != null) {
                throw new IOException("The original deployment publication receipt is absent");
            }
            return;
        }
        if (packages == null || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Deployment publication requires its configured package directory and receipt");
        }
        if ((int) Files.getAttribute(marker, "unix:nlink", LinkOption.NOFOLLOW_LINKS) != 1
                || ((int) Files.getAttribute(marker, "unix:mode", LinkOption.NOFOLLOW_LINKS) & 0077) != 0) {
            throw new IOException("Deployment publication receipt is not private");
        }
        Properties record = new Properties();
        MessageDigest digest = sha256();
        try (var input = new DigestInputStream(Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS), digest)) {
            record.load(input);
            if (expectedReceipt != null && !HexFormat.of().formatHex(digest.digest()).equals(expectedReceipt)) {
                throw new IOException("Deployment publication receipt differs from the requested digest");
            }
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Invalid deployment publication receipt", malformed);
        }
        Path dir = packages.toRealPath();
        if ((!"1".equals(record.getProperty("format")) && !returned(record)) || !registry.toString().equals(record.getProperty("registry"))
                || !key(registry.getRoot()).equals(record.getProperty("root"))
                || !key(registry.getParent()).equals(record.getProperty("registryDirectory"))
                || !dir.toString().equals(record.getProperty("packages"))
                || !key(dir).equals(record.getProperty("packagesDirectory"))) {
            throw new IOException("Deployment publication layout differs from its receipt");
        }
        Path done = null;
        if (returned(record)) {
            done = CloudDeploymentReceipt.completionPath(registry, "install", record);
            if (!done.getFileName().toString().equals(record.getProperty("completion"))
                    || !Files.notExists(done, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Conflicting cloud installation completion receipt");
            }
        }
        Path archive = child(dir, record.getProperty("archive"), "", ".dp");
        Path stagedArchive = child(dir, record.getProperty("stagedArchive"), ".registered-dp-", ".tmp");
        Path stagedRegistry = child(registry.getParent(), record.getProperty("stagedRegistry"), ".dpa-", ".pending");
        boolean archivePending = pending(archive, stagedArchive, record, "Archive");
        boolean registryPending = pending(registry, stagedRegistry, record, "Registry");
        if (archivePending && !registryPending) {
            throw new IOException("Registry already published before its archive");
        }
        if (registryPending) {
            DeploymentPackageRegistry.verifyReplacement(registry, stagedRegistry);
        }
        if (archivePending) {
            Files.move(stagedArchive, archive, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        sync(dir);
        if (registryPending) {
            Files.move(stagedRegistry, registry, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        sync(registry.getParent());
        if (done == null) {
            Files.delete(marker);
        } else {
            Files.move(marker, done, StandardCopyOption.ATOMIC_MOVE);
        }
        sync(registry.getParent());
    }

    private static Path child(Path directory, String name, String prefix, String suffix) throws IOException {
        if (name == null || name.contains("/") || name.indexOf(0) >= 0 || !name.startsWith(prefix)
                || !name.endsWith(suffix) || name.length() <= prefix.length() + suffix.length()) {
            throw new IOException("Invalid deployment publication file name");
        }
        return directory.resolve(name);
    }

    private static boolean pending(Path target, Path staged, Properties record, String member) throws IOException {
        String current = identity(target);
        String prepared = identity(staged);
        String next = record.getProperty("next" + member);
        if (next != null && !next.equals("absent")) {
            if (current.equals(next) && prepared.equals("absent")) {
                return false;
            }
            if (current.equals(record.getProperty("previous" + member)) && prepared.equals(next)) {
                return true;
            }
        }
        throw new IOException("Deployment publication " + member + " differs from its original files");
    }

    static void sync(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
