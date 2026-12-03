/*******************************************************************************
 * Copyright (c) 2011, 2020 Eurotech and/or its affiliates and others
 * 
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 * 
 * SPDX-License-Identifier: EPL-2.0
 * 
 * Contributors:
 *  Eurotech
 *******************************************************************************/

package org.eclipse.kura.core.deployment.download;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

import org.eclipse.kura.core.deployment.DeploymentPackageOptions;
import org.eclipse.kura.core.deployment.install.DeploymentPackageInstallOptions;
import org.eclipse.kura.core.deployment.util.FileUtilities;

public final class DownloadFileUtilities {

    private DownloadFileUtilities() {
    }

    public static File getDpDownloadFile(DeploymentPackageInstallOptions options) throws IOException {
        return (options.getSystemUpdate() ? getSystemUpdateFile(options, options.getDownloadDirectory())
                : resolve(options, options.getDownloadDirectory(), ".dp", "_")).toFile();
    }

    public static Path getVerifierFile(DeploymentPackageInstallOptions options, String directory) throws IOException {
        return resolve(options, directory, ".sh_verifier.sh", "-");
    }

    public static Path getSystemUpdateFile(DeploymentPackageOptions options, String directory) throws IOException {
        return resolve(options, directory, ".sh", "-");
    }

    public static boolean deleteDownloadedFile(DeploymentPackageInstallOptions options) throws IOException {
        return Files.deleteIfExists(getDpDownloadFile(options).toPath());
    }

    public static boolean existsAsRegularFile(Path path) throws IOException {
        try {
            if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()) {
                throw new IOException("Deployment artifact must be a regular file");
            }
            return true;
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    private static Path resolve(DeploymentPackageOptions options, String directory, String extension,
            String separator) throws IOException {
        String name = options.getDpName();
        String version = options.getDpVersion();
        validateSegment(name);
        validateSegment(version);
        Path parent = Path.of(directory).toRealPath();
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Deployment staging directory is unavailable");
        }
        Path target = parent.resolve(FileUtilities.getFileName(name, version, extension, separator));
        existsAsRegularFile(target);
        return target;
    }

    private static void validateSegment(String value) throws IOException {
        if (value == null || ".".equals(value) || "..".equals(value)
                || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("Invalid deployment artifact name or version");
        }
    }
}
