/* SPDX-License-Identifier: EPL-2.0 */
package org.eclipse.kura.internal.deployment.registry;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FelixDispatchTest {
    @TempDir Path directory;

    @Test
    void sameThreadCannotReenterThroughAnAlias() throws Exception {
        Path registry = Files.createFile(directory.resolve("registry"));
        Path alias = Files.createSymbolicLink(directory.resolve("alias"), registry);
        DeploymentPackageRegistry.dispatch(registry.toString(), () -> {
            assertThrows(IOException.class, () -> DeploymentPackageRegistry.dispatch(alias.toString(), () -> fail("nested dispatch")));
            return null;
        });
        assertEquals("released", DeploymentPackageRegistry.dispatch(alias.toString(), () -> "released"));
    }

    @Test
    void startupCannotReinstallTheArchiveFromAnObsoleteQueueEntry() throws Exception {
        Path source = Files.writeString(directory.resolve("kept.dp"), "retained source");
        Path registry = Files.createFile(directory.resolve("dpa.properties"));
        assertThrows(IOException.class, () -> DeploymentPackageRegistry.admitRegisteredStartup(registry.toString(),
                ISO_8859_1, directory.toString(), source.toUri().toString()));
        assertEquals("retained source", Files.readString(source));
    }
}
