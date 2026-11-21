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
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.util.Objects;
import java.util.Properties;

public final class DeploymentPackageRegistry {

    private DeploymentPackageRegistry() {
    }

    static Path resolve(String filename) throws IOException {
        if (filename == null || filename.isEmpty()) {
            throw new IOException("Deployment package registry path is missing");
        }
        Path path = Path.of(filename).toAbsolutePath();
        try {
            return path.toRealPath();
        } catch (NoSuchFileException e) {
            if (Files.isSymbolicLink(path)) {
                throw e;
            }
            return path.getParent().toRealPath().resolve(path.getFileName());
        }
    }

    @FunctionalInterface
    public interface FelixOperation<T, E extends Exception> {
        T run() throws IOException, E;
    }

    /** Serialize both bundles' Felix calls through registry publication in the same Main. */
    public static <T, E extends Exception> T dispatch(String filename, FelixOperation<T, E> operation)
            throws IOException, E {
        if (filename == null || filename.isEmpty()) {
            throw new IOException("Deployment package registry path is missing");
        }
        // getCanonicalPath also supports the first install, before the registry directory exists.
        var registry = Path.of(filename).toFile();
        String original = registry.getCanonicalPath();
        String monitor = ("org.eclipse.kura.deployment.dispatch:" + original).intern();
        if (Thread.holdsLock(monitor)) {
            throw new IOException("Nested Felix deployment on the same registry");
        }
        synchronized (monitor) {
            if (Thread.currentThread().isInterrupted() || !original.equals(registry.getCanonicalPath())) {
                throw new IOException("Deployment interrupted or registry changed while waiting");
            }
            return operation.run();
        }
    }

    public static void requireNoPendingPublication(String filename) throws IOException {
        if (filename == null || filename.isEmpty()) {
            throw new IOException("Deployment package registry path is missing");
        }
        Path path = Path.of(filename).toAbsolutePath();
        // A first install may create both the package directory and the registry.
        if (!Files.notExists(path.getParent())
                && !Files.notExists(ArchivePublication.receipt(resolve(filename)), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Read the original pending deployment publication before installing another package");
        }
    }

    /** A durable uninstall only permits startup reads of the other original registered archives. */
    public static void admitRegisteredStartup(String filename, Charset charset, String packages, String url)
            throws IOException {
        Path path = resolve(filename);
        Properties pending = CloudDeploymentReceipt.pending(path, Path.of(packages));
        if (pending == null) {
            requireNoPendingPublication(filename);
            if (!read(path, charset).containsValue(url)) {
                throw new IOException("Startup archive is no longer registered");
            }
            return;
        }
        Properties entries = read(path, charset);
        String target = CloudDeploymentReceipt.INSTALL.equals(pending.getProperty("format"))
                ? pending.getProperty("targetName") : pending.getProperty("name");
        if (target == null || !entries.containsValue(url) || url.equals(entries.getProperty(target))
                || url.equals(pending.getProperty("url"))) {
            throw new IOException("Deployment outcome is unknown for the original registered package");
        }
        Path input = Path.of(java.net.URI.create(url)).toRealPath();
        if (!input.getParent().equals(Path.of(packages).toRealPath()) || !Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Unexpected registered startup archive");
        }
        try (var jar = new java.util.jar.JarFile(input.toFile())) {
            var manifest = jar.getManifest();
            String name = manifest == null ? null : manifest.getMainAttributes().getValue("DeploymentPackage-SymbolicName");
            if (name == null || name.equals(target) || !url.equals(entries.getProperty(name))) {
                throw new IOException("Startup archive does not match its original package");
            }
        }
    }

    public static Properties read(String filename, Charset charset) throws IOException {
        return read(filename, charset, null);
    }

    public static Properties read(String filename, Charset charset, String packages) throws IOException {
        Path path = resolve(filename);
        Path receipt = ArchivePublication.receipt(path);
        Properties entries = read(path, charset);
        while (!Files.notExists(receipt, LinkOption.NOFOLLOW_LINKS)) {
            Properties job = packages == null ? null : CloudDeploymentReceipt.pending(path, Path.of(packages));
            if (job != null && !ArchivePublication.returned(job)) {
                return entries;
            }
            withLock(path, () -> ArchivePublication.recover(path, packages == null ? null : Path.of(packages)));
            entries = read(path, charset);
        }
        return entries;
    }

    /** Resume only the supplied receipt under the same lock used by the two live installation paths. */
    public static void recoverPublication(Path registry, Path packages, String receiptSha256) throws IOException {
        if (receiptSha256 == null || !receiptSha256.matches("[0-9a-f]{64}")) {
            throw new IOException("Expected the SHA-256 of the original deployment publication receipt");
        }
        Path path = resolve(registry.toString());
        if (Files.notExists(ArchivePublication.receipt(path), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The original deployment publication receipt is absent");
        }
        withLock(path, () -> ArchivePublication.recover(path, packages, receiptSha256));
    }

    static Properties read(Path path, Charset charset) throws IOException {
        Properties entries = new Properties();
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            return entries;
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid deployment package registry: " + path);
        }
        try (var input = Files.newBufferedReader(path, charset)) {
            entries.load(input);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid deployment package registry: " + path, e);
        }
        return entries;
    }

    public static void registerArchive(String filename, Charset charset, String name, Path source, Path destination,
            boolean retainSource) throws IOException {
        Files.createDirectories(destination.toAbsolutePath().getParent());
        Path path = resolve(filename);
        String url = "file:" + destination;
        // Restarting from an already registered archive needs no write access.
        if (sameArchive(source, destination) && url.equals(read(filename, charset,
                destination.toAbsolutePath().getParent().toString()).getProperty(name))) {
            return;
        }
        withLock(path, () -> {
            ArchivePublication.recover(path, destination.toAbsolutePath().getParent());
            Properties entries = read(path, charset);
            String previous = (String) entries.setProperty(name, url);
            boolean sameFile = sameArchive(source, destination);
            if (url.equals(previous)) {
                if (!sameFile) {
                    publishArchive(source, destination, retainSource);
                }
            } else if (sameFile) {
                store(path, entries);
            } else {
                publishPair(path, entries, source, destination, retainSource);
            }
            if (!retainSource && !sameFile) {
                Files.delete(source);
            }
        });
    }

    private static boolean sameArchive(Path source, Path destination) throws IOException {
        return Files.exists(destination) && Files.isSameFile(source, destination);
    }

    static void publishArchive(Path source, Path destination, boolean retainSource) throws IOException {
        Path staged = stageArchive(source, destination, retainSource);
        try {
            Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            ArchivePublication.sync(destination.toAbsolutePath().getParent());
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static void publishPair(Path path, Properties entries, Path source, Path destination, boolean retainSource)
            throws IOException {
        Path stagedRegistry;
        try {
            stagedRegistry = stageRegistry(path, entries);
        } catch (IOException failure) {
            // Preserve the established first-install recovery copy without overwriting a retained archive.
            if (Files.notExists(destination, LinkOption.NOFOLLOW_LINKS)) {
                publishArchive(source, destination, retainSource);
            }
            throw failure;
        }
        Path stagedArchive = null;
        try {
            stagedArchive = stageArchive(source, destination, retainSource);
            ArchivePublication.prepare(path, destination, stagedRegistry, stagedArchive);
            ArchivePublication.recover(path, destination.toAbsolutePath().getParent());
        } finally {
            // Once issued, only the original receipt can decide what to publish.
            if (Files.notExists(ArchivePublication.receipt(path), LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(stagedRegistry);
                if (stagedArchive != null) {
                    Files.deleteIfExists(stagedArchive);
                }
            }
        }
    }

    static Path stageArchive(Path source, Path destination, boolean retainSource) throws IOException {
        Path directory = destination.toAbsolutePath().getParent();
        Path staged = Files.createTempFile(directory, ".registered-dp-", ".tmp");
        boolean ready = false;
        try {
            if (retainSource) {
                // Distribution archives can be read-only. Give the installed copy its own private mode.
                try (var output = Files.newOutputStream(staged)) {
                    Files.copy(source, output);
                }
            } else {
                Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            }
            try (var archive = FileChannel.open(staged, StandardOpenOption.READ)) {
                archive.force(true);
            }
            ready = true;
            return staged;
        } finally {
            if (!ready) {
                Files.deleteIfExists(staged);
            }
        }
    }

    public static void update(String filename, Charset charset, String name, String url) throws IOException {
        update(filename, charset, name, url, null);
    }

    public static void removeRegistered(String filename, Charset charset, String name, String expectedUrl)
            throws IOException {
        update(filename, charset, name, null, Objects.requireNonNull(expectedUrl));
    }

    private static void update(String filename, Charset charset, String name, String url, String expectedUrl)
            throws IOException {
        Path path = resolve(filename);
        if (expectedUrl == null && Objects.equals(read(filename, charset).getProperty(name), url)) {
            return;
        }
        withLock(path, () -> {
            ArchivePublication.recover(path, null);
            Properties entries = read(path, charset);
            if (expectedUrl != null && !expectedUrl.equals(entries.getProperty(name))) {
                throw new IOException("Deployment package registration changed: " + name);
            }
            Object previous = url == null ? entries.remove(name) : entries.setProperty(name, url);
            if (!Objects.equals(previous, url)) {
                store(path, entries);
            }
        });
    }

    @FunctionalInterface
    interface RegistryEdit {
        void run() throws IOException;
    }

    static void withLock(Path path, RegistryEdit edit) throws IOException {
        Path lock = path.resolveSibling("." + path.getFileName() + ".lock");
        // The two bundles have separate class loaders. Serialize in-JVM lockers before taking the OS lock.
        synchronized (lock.toString().intern()) {
            try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS); var ignored = channel.lock()) {
                edit.run();
            }
        }
    }

    static void store(Path path, Properties entries) throws IOException {
        Path staged = stageRegistry(path, entries);
        try {
            publishRegistry(staged, path);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    static Path stageRegistry(Path path, Properties entries) throws IOException {
        Path staged = Files.createTempFile(path.getParent(), ".dpa-", ".pending");
        boolean ready = false;
        try {
            if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(path, staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            }
            verifyReplacement(path, staged);
            try (var output = FileChannel.open(staged, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                entries.store(Channels.newOutputStream(output), null);
                output.force(true);
            }
            ready = true;
            return staged;
        } finally {
            if (!ready) {
                Files.deleteIfExists(staged);
            }
        }
    }

    // Apply the same file write and ownership checks on recovery as on ordinary replacement.
    static void verifyReplacement(Path registry, Path staged) throws IOException {
        if ((int) Files.getAttribute(staged, "unix:nlink", LinkOption.NOFOLLOW_LINKS) != 1) {
            throw new IOException("Deployment registry candidate has additional links");
        }
        if (Files.notExists(registry, LinkOption.NOFOLLOW_LINKS)) {
            if (((int) Files.getAttribute(staged, "unix:mode", LinkOption.NOFOLLOW_LINKS) & 0077) != 0) {
                throw new IOException("New deployment registry is not private");
            }
            return;
        }
        try (var ignored = FileChannel.open(registry, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            var original = Files.readAttributes(registry, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            var candidate = Files.readAttributes(staged, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if ((int) Files.getAttribute(registry, "unix:nlink", LinkOption.NOFOLLOW_LINKS) != 1
                    || !original.owner().equals(candidate.owner()) || !original.group().equals(candidate.group())
                    || !original.permissions().equals(candidate.permissions())) {
                throw new IOException("Cannot preserve deployment registry access on recovery");
            }
        }
    }

    private static void publishRegistry(Path staged, Path path) throws IOException {
        Files.move(staged, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (var directory = FileChannel.open(path.getParent(), StandardOpenOption.READ)) {
            directory.force(true);
        }
    }
}
