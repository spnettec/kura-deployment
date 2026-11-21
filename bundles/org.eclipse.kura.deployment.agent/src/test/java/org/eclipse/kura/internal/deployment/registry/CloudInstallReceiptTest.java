/* SPDX-License-Identifier: EPL-2.0 */
package org.eclipse.kura.internal.deployment.registry;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.eclipse.kura.internal.deployment.registry.CloudDeploymentReceipt.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CloudInstallReceiptTest {
    @TempDir Path root;

    CloudInstallReceipt job() throws IOException {
        return new CloudInstallReceipt(root.resolve("dpa.properties").toString(), root.toString(), 41,
                "package", "gateway", "requester", "publisher");
    }

    @Test
    void unconfirmedFelixCallCannotBeFinishedByAnotherWorker() throws Exception {
        var worker = job();
        Path input = Files.writeString(root.resolve("incoming.dp"), "original input");
        Path retained = worker.issue(input);
        assertEquals(UNKNOWN, job().inspect());
        assertThrows(IOException.class, () -> job().complete("package", root.resolve("package.dp"), ISO_8859_1));
        assertThrows(IOException.class, () -> job().issue(input));
        assertEquals("original input", Files.readString(retained));
        Files.writeString(input, "different input");
        assertThrows(IOException.class, () -> worker.complete("package", root.resolve("package.dp"), ISO_8859_1));
        assertEquals(UNKNOWN, job().inspect());
        assertFalse(Files.exists(root.resolve("package.dp")));
    }

    @Test
    void returnedJobUsesOriginalPairRecoveryBeforeReportingCompleted() throws Exception {
        var worker = job();
        Path registry = worker.registry;
        Path archive = root.resolve("package_1.0.0.dp");
        Path staged = worker.issue(Files.writeString(root.resolve("incoming.dp"), "deployed bytes"));
        Properties rows = new Properties();
        rows.setProperty("package", "file:" + archive);
        Properties issued = CloudDeploymentReceipt.read(ArchivePublication.receipt(registry));
        Path stagedRegistry = DeploymentPackageRegistry.stageRegistry(registry, rows);
        ArchivePublication.prepare(registry, archive, stagedRegistry, staged, issued);
        assertEquals(UNKNOWN, job().inspect());
        assertFalse(Files.exists(archive));
        assertEquals(rows, DeploymentPackageRegistry.read(registry.toString(), ISO_8859_1, root.toString()));
        assertEquals(COMPLETED, job().inspect());
        assertEquals("deployed bytes", Files.readString(archive));
        assertFalse(Files.exists(ArchivePublication.receipt(registry)));
    }
}
