/* SPDX-License-Identifier: EPL-2.0 */
package org.eclipse.kura.internal.deployment.registry;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.eclipse.kura.internal.deployment.registry.CloudDeploymentReceipt.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CloudUninstallReceiptTest {
    @TempDir Path directory;
    private Path registry;
    private Path archive;
    private String url;

    @BeforeEach
    void createRegistration() throws IOException {
        registry = directory.resolve("dpa.properties");
        archive = Files.writeString(directory.resolve("example_1.dp"), "original");
        url = archive.toUri().toString();
        Files.writeString(registry, "example=" + url);
    }

    private CloudUninstallReceipt receipt(String name) throws IOException {
        return new CloudUninstallReceipt(registry.toString(), directory.toString(), 15, name, "site", "user", "pid");
    }

    @Test
    void originalJobRemainsReadableWithoutAnotherDispatch() throws Exception {
        var worker = receipt("example");
        assertEquals(ABSENT, worker.inspect());
        assertFalse(Files.exists(directory.resolve(".dpa.properties.lock")));
        worker.bindExecutionOptions("1", false, 0);
        worker.issue(url, "1", ISO_8859_1);
        var marker = ArchivePublication.receipt(registry);
        var identity = ArchivePublication.identity(marker);
        var restart = receipt("example");
        assertEquals(UNKNOWN, restart.inspect());
        assertThrows(IOException.class, () -> restart.complete(ISO_8859_1));
        assertThrows(IOException.class, () -> restart.issue(url, "1", ISO_8859_1));
        assertThrows(IOException.class, () -> DeploymentPackageRegistry.requireNoPendingPublication(registry.toString()));
        assertThrows(IOException.class, () -> receipt("another").inspect());
        restart.bindExecutionOptions("2", true, 5);
        assertThrows(IOException.class, restart::inspect);
        assertEquals(identity, ArchivePublication.identity(marker));
        worker.complete(ISO_8859_1);
        assertEquals(COMPLETED, receipt("example").inspect());
        assertFalse(Files.exists(archive));
        assertFalse(Files.exists(marker));
        try (var paths = Files.newDirectoryStream(directory, "*.done")) {
            assertEquals(identity, ArchivePublication.identity(paths.iterator().next()));
        }
        assertFalse(DeploymentPackageRegistry.read(registry, ISO_8859_1).containsKey("example"));
    }

    @Test
    void replacedArchiveCannotBeRemoved() throws Exception {
        var worker = receipt("example");
        worker.issue(url, "1", ISO_8859_1);
        Files.writeString(archive, "replacement");
        assertThrows(IOException.class, () -> worker.complete(ISO_8859_1));
        assertEquals(UNKNOWN, receipt("example").inspect());
        assertEquals("replacement", Files.readString(archive));
        assertEquals(url, DeploymentPackageRegistry.read(registry, ISO_8859_1).getProperty("example"));
    }

    @Test
    void receiptCopiedIntoAnotherInstallationCannotAuthorizeReadback() throws Exception {
        receipt("example").issue(url, "1", ISO_8859_1);
        Path other = Files.createDirectory(directory.resolve("other"));
        Path otherRegistry = other.resolve("dpa.properties");
        Files.copy(ArchivePublication.receipt(registry), ArchivePublication.receipt(otherRegistry));
        var copy = new CloudUninstallReceipt(otherRegistry.toString(), other.toString(), 15, "example", "site", "user", "pid");
        assertThrows(IOException.class, copy::inspect);
    }
}
