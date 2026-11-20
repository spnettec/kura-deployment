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

    private static Path resolve(String filename) throws IOException {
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

    public static Properties read(String filename, Charset charset) throws IOException {
        return read(resolve(filename), charset);
    }

    private static Properties read(Path path, Charset charset) throws IOException {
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
        Path directory = destination.toAbsolutePath().getParent();
        Files.createDirectories(directory);
        boolean sameFile = Files.exists(destination) && Files.isSameFile(source, destination);
        if (!sameFile) {
            Path staged = Files.createTempFile(directory, ".registered-dp-", ".tmp");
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
                Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                try (var parent = FileChannel.open(directory, StandardOpenOption.READ)) {
                    parent.force(true);
                }
            } finally {
                Files.deleteIfExists(staged);
            }
        }
        update(filename, charset, name, "file:" + destination);
        if (!retainSource && !sameFile) {
            Files.delete(source);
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
        if (expectedUrl == null && Objects.equals(read(path, charset).getProperty(name), url)) {
            return;
        }
        Path lock = path.resolveSibling("." + path.getFileName() + ".lock");
        // The two bundles have separate class loaders. Serialize in-JVM lockers before taking the OS lock.
        synchronized (lock.toString().intern()) {
            try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS); var ignored = channel.lock()) {
                Properties entries = read(path, charset);
                if (expectedUrl != null && !expectedUrl.equals(entries.getProperty(name))) {
                    throw new IOException("Deployment package registration changed: " + name);
                }
                Object previous = url == null ? entries.remove(name) : entries.setProperty(name, url);
                if (!Objects.equals(previous, url)) {
                    store(path, entries);
                }
            }
        }
    }

    private static void store(Path path, Properties entries) throws IOException {
        Path staged = Files.createTempFile(path.getParent(), ".dpa-", ".pending");
        try {
            if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                // Honor write access to the file even when its parent permits replacement.
                try (var ignored = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    if ((int) Files.getAttribute(path, "unix:nlink") != 1) {
                        throw new IOException("Cannot replace a multiply linked deployment package registry: " + path);
                    }
                    Files.copy(path, staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    var before = Files.readAttributes(path, PosixFileAttributes.class);
                    var after = Files.readAttributes(staged, PosixFileAttributes.class);
                    if (!before.owner().equals(after.owner()) || !before.group().equals(after.group())
                            || !before.permissions().equals(after.permissions())) {
                        throw new IOException("Cannot preserve deployment package registry permissions: " + path);
                    }
                }
            }
            try (var output = FileChannel.open(staged, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                entries.store(Channels.newOutputStream(output), null);
                output.force(true);
            }
            Files.move(staged, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try (var directory = FileChannel.open(path.getParent(), StandardOpenOption.READ)) {
                directory.force(true);
            }
        } finally {
            Files.deleteIfExists(staged);
        }
    }
}
