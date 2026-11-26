/*******************************************************************************
 * Copyright (c) 2026 Contributors to the Eclipse Foundation
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 available at
 * https://www.eclipse.org/legal/epl-2.0/
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.internal.deployment.registry;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArchivePublicationTest {
    @TempDir
    Path temp;
    private Path registry;
    private Path packages;
    private Path archive;
    private Path stagedArchive;
    private Path stagedRegistry;

    @BeforeEach
    void prepare() throws IOException {
        packages = Files.createDirectory(temp.resolve("packages")).toRealPath();
        registry = Files.writeString(temp.resolve("dpa.properties"), "business=file:/previous.dp\n").toRealPath();
        archive = Files.writeString(packages.resolve("business_2.0.0.dp"), "previous archive");
        stagedArchive = Files.writeString(Files.createTempFile(packages, ".registered-dp-", ".tmp"), "new archive");
        stagedRegistry = Files.writeString(Files.createTempFile(registry.getParent(), ".dpa-", ".pending"),
                "business=file:" + archive + "\n");
        Files.setPosixFilePermissions(stagedRegistry, Files.getPosixFilePermissions(registry));
        ArchivePublication.prepare(registry, archive, stagedRegistry, stagedArchive);
    }

    private void assertRecovered() throws IOException {
        assertEquals("file:" + archive,
                DeploymentPackageRegistry.read(registry.toString(), ISO_8859_1, packages.toString())
                        .getProperty("business"));
        assertEquals("new archive", Files.readString(archive));
        assertFalse(Files.exists(stagedArchive));
        assertFalse(Files.exists(stagedRegistry));
        assertFalse(Files.exists(ArchivePublication.receipt(registry)));
    }

    @Test
    void explicitRecoveryRequiresTheOriginalReceiptUnderTheRegistryLock() throws Exception {
        Path receipt = ArchivePublication.receipt(registry);
        String digest = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(receipt)));
        assertThrows(IOException.class, () -> DeploymentPackageRegistry.recoverPublication(registry, packages,
                "0".repeat(64)));
        assertEquals("previous archive", Files.readString(archive));
        assertTrue(Files.exists(stagedRegistry));
        DeploymentPackageRegistry.recoverPublication(registry, packages, digest);
        assertRecovered();
        assertThrows(IOException.class, () -> DeploymentPackageRegistry.recoverPublication(registry, packages, digest));
    }

    @Test
    void completesBothOriginalRenames() throws IOException {
        assertThrows(IOException.class, () -> DeploymentPackageRegistry.requireNoPendingPublication(registry.toString()));
        assertRecovered();
        DeploymentPackageRegistry.requireNoPendingPublication(registry.toString());
    }

    @Test
    void completesOnlyRemainingRename() throws IOException {
        Files.move(stagedArchive, archive, ATOMIC_MOVE, REPLACE_EXISTING);
        Path retained = archive.toRealPath();
        Object originalInode = Files.getAttribute(retained, "unix:ino");
        assertRecovered();
        assertEquals(originalInode, Files.getAttribute(archive, "unix:ino"));
    }

    @Test
    void retiresReceiptAfterBothRenames() throws IOException {
        Files.move(stagedArchive, archive, ATOMIC_MOVE, REPLACE_EXISTING);
        Files.move(stagedRegistry, registry, ATOMIC_MOVE, REPLACE_EXISTING);
        Object originalInode = Files.getAttribute(registry, "unix:ino");
        assertRecovered();
        assertEquals(originalInode, Files.getAttribute(registry, "unix:ino"));
    }

    @Test
    void sharedReceiptCannotAuthorizePublication() throws IOException {
        Path receipt = ArchivePublication.receipt(registry);
        Files.setPosixFilePermissions(receipt, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw----"));
        assertThrows(IOException.class, () -> DeploymentPackageRegistry.read(registry.toString(), ISO_8859_1,
                packages.toString()));
        assertEquals("previous archive", Files.readString(archive));
        assertTrue(Files.exists(stagedRegistry));
        assertTrue(Files.exists(receipt));
    }

    @Test
    void changedRegistryOrDifferentDirectoryPreservesBothOriginalStages() throws IOException {
        assertThrows(IOException.class, () -> DeploymentPackageRegistry.read(registry.toString(), ISO_8859_1,
                temp.toString()));
        Files.writeString(registry, "business=file:/admin-change.dp\n");
        assertThrows(IOException.class, () -> DeploymentPackageRegistry.read(registry.toString(), ISO_8859_1,
                packages.toString()));
        assertEquals("previous archive", Files.readString(archive));
        assertEquals("new archive", Files.readString(stagedArchive));
        assertTrue(Files.exists(stagedRegistry));
        assertTrue(Files.exists(ArchivePublication.receipt(registry)));
    }
}
