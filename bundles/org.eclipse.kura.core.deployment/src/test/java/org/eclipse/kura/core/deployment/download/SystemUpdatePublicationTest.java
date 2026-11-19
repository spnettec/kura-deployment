/*******************************************************************************
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.core.deployment.download;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Properties;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SystemUpdatePublicationTest {

    @TempDir
    Path temporary;
    private Path verification;
    private Path script;
    private Path verifier;

    @BeforeEach
    void directories() throws IOException {
        Path base = this.temporary.toRealPath();
        this.script = Files.createDirectory(base.resolve("downloads")).resolve("update-1.0.sh");
        this.verification = Files.createDirectory(base.resolve("verifiers"));
        this.verifier = this.verification.resolve("update-1.0.sh_verifier.sh");
    }

    @Test
    void mixedStateFencesReadersAndKeepsOriginalIdentityAndBytes() throws Exception {
        Files.writeString(this.script, "old script");
        Files.writeString(this.verifier, "old verifier");
        Path candidate = staged(this.script, "new script");
        Path check = staged(this.verifier, "new verifier");
        try (var publication = open()) {
            publication.prepare(this.script, candidate, this.verifier, check, 31);
            Files.move(check, this.verifier, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        Properties original = receipt();
        try (var publication = open()) {
            assertThrows(IOException.class, () -> publication.isAvailable(this.script));
            assertThrows(IOException.class, publication::requireVerifier);
            assertThrows(IOException.class, () -> publication.requireNewDownload(this.script, 31));
            assertThrows(IOException.class, () -> publication.retire(this.script));
        }
        assertEquals(original, receipt());
        assertEquals("old script", Files.readString(this.script));
        assertEquals("new verifier", Files.readString(this.verifier));
        assertEquals("old script", Files.readString(this.script.resolveSibling(original.getProperty("oldScript"))));
        assertEquals("old verifier", Files.readString(this.verifier.resolveSibling(original.getProperty("oldVerifier"))));
    }

    @Test
    void completePairReconcilesUsingOriginalIdWithoutReplacingEitherFile() throws Exception {
        Path candidate = staged(this.script, "new script");
        Path check = staged(this.verifier, "new verifier");
        try (var publication = open()) {
            publication.prepare(this.script, candidate, this.verifier, check, 35);
            Files.move(check, this.verifier, StandardCopyOption.ATOMIC_MOVE);
            Files.move(candidate, this.script, StandardCopyOption.ATOMIC_MOVE);
        }
        Object scriptKey = fileKey(this.script);
        Object verifierKey = fileKey(this.verifier);
        Properties before = receipt();
        assertEquals("PREPARED", before.getProperty("phase"));
        try (var publication = open()) {
            assertTrue(publication.isAvailable(this.script));
            publication.requireVerifier();
            assertThrows(IOException.class, () -> publication.requireNewDownload(this.script, 35));
        }
        Properties after = receipt();
        before.setProperty("phase", "COMMITTED");
        assertEquals(before, after);
        assertEquals(scriptKey, fileKey(this.script));
        assertEquals(verifierKey, fileKey(this.verifier));
    }

    @Test
    void durableRetirementRemovesBothMembersAndAllowsADifferentJob() throws Exception {
        Path candidate = staged(this.script, "new script");
        Path check = staged(this.verifier, "new verifier");
        try (var publication = open()) {
            publication.publish(this.script, candidate, this.verifier, check, 37);
            assertTrue(publication.retire(this.script));
            assertFalse(publication.isAvailable(this.script));
            assertFalse(publication.retire(this.script));
            assertThrows(IOException.class, () -> publication.requireNewDownload(this.script, 37));
            assertFalse(Files.exists(this.verifier));
            publication.publish(this.script, staged(this.script, "next script"),
                    this.verifier, staged(this.verifier, "next verifier"), 38);
            publication.requirePublished(this.script);
        }
        assertEquals("next script", Files.readString(this.script));
        assertEquals("next verifier", Files.readString(this.verifier));
    }

    @Test
    void guardExcludesConcurrentReadersAndLeavesLegacyArtifactsAvailable() throws Exception {
        Files.writeString(this.script, "legacy script");
        try (var publication = open()) {
            assertTrue(publication.isAvailable(this.script));
            assertThrows(IOException.class, this::open);
        }
        try (var publication = open()) {
            assertTrue(publication.isAvailable(this.script));
        }
    }

    private SystemUpdatePublication open() throws IOException {
        return SystemUpdatePublication.open(this.verification, this.script.getFileName().toString());
    }

    private Properties receipt() throws IOException {
        try (var paths = Files.list(this.verification)) {
            Path path = paths.filter(p -> p.getFileName().toString().endsWith(".properties")).findFirst().orElseThrow();
            Properties properties = new Properties();
            try (var bytes = Files.newInputStream(path)) {
                properties.load(bytes);
            }
            return properties;
        }
    }

    private static Path staged(Path destination, String content) throws IOException {
        return Files.writeString(Files.createTempFile(destination.getParent(), "stage-", ".partial"), content);
    }

    private static Object fileKey(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    }
}
