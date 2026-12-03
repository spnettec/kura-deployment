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
import java.util.UUID;

import org.eclipse.kura.internal.deployment.registry.CloudDeploymentReceipt.Outcome;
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
    void inspectionDoesNotCreateMissingPublicationLock() throws IOException {
        assertThrows(IOException.class, () -> SystemUpdatePublication.openRecorded(this.verification, "update-1.0.sh"));
        try (var files = Files.list(this.verification)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void inspectionRequiresMatchingOriginalDispatchAndSuccess() throws Exception {
        String id = UUID.randomUUID().toString();
        String prefix = ".execution-" + id + "-";
        String record = id + "\n1234\n";
        var constructor = SystemUpdateExecution.class.getDeclaredConstructor(Path.class, Path.class, String.class,
                String.class, boolean.class);
        constructor.setAccessible(true);
        var execution = constructor.newInstance(this.verification, this.verification, id, "1234", true);
        assertEquals(Outcome.ABSENT, execution.inspectResult());
        Files.writeString(this.verification.resolve(prefix + "update.sh.claim"), record);
        assertEquals(Outcome.UNKNOWN, execution.inspectResult());
        Files.writeString(this.verification.resolve(prefix + "update.sh.success"), record);
        assertEquals(Outcome.UNKNOWN, execution.inspectResult());
        Files.writeString(this.verification.resolve(prefix + "verify.sh.claim"), record);
        Path success = Files.writeString(this.verification.resolve(prefix + "verify.sh.success"), id + "\n1235\n");
        assertEquals(Outcome.UNKNOWN, execution.inspectResult());
        Files.writeString(success, record);
        assertEquals(Outcome.COMPLETED, execution.inspectResult());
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
    void explicitRecoveryUsesOriginalIdAndRetainsBothVersions() throws Exception {
        Files.writeString(this.script, "old script");
        Files.writeString(this.verifier, "old verifier");
        Object originalVerifier = fileKey(this.verifier);
        prepareMixed();
        Object stagedVerifier = fileKey(this.verifier);
        Properties before = receipt();
        String id = before.getProperty("id");

        try (var publication = open()) {
            assertThrows(IOException.class, () -> publication.restoreOriginal("incorrect-id"));
            assertEquals(before, receipt());
            assertTrue(publication.restoreOriginal(id));
            assertFalse(publication.restoreOriginal(id));
            assertThrows(IOException.class, () -> publication.requirePublished(this.script));
            assertThrows(IOException.class, publication::requireVerifier);
            assertThrows(IOException.class, () -> publication.retire(this.script));
            assertThrows(IOException.class, () -> publication.requireNewDownload(this.script, 45));
        }

        Path abandoned = this.verifier.resolveSibling(".publication-abandoned-" + id + "-verifier");
        assertEquals("new verifier", Files.readString(abandoned));
        assertEquals(stagedVerifier, fileKey(abandoned));
        assertEquals("old verifier", Files.readString(this.verifier));
        assertEquals(originalVerifier, fileKey(this.verifier));
        before.setProperty("phase", "ROLLED_BACK");
        before.setProperty("rollbackMember", "verifier");
        assertEquals(before, receipt());
    }

    @Test
    void recoveryPreflightRejectsChangedOriginalBeforeWritingIntent() throws Exception {
        Files.writeString(this.script, "old script");
        Files.writeString(this.verifier, "old verifier");
        prepareMixed();
        Properties before = receipt();
        Files.writeString(this.script.resolveSibling(before.getProperty("oldScript")), "changed preimage");
        try (var publication = open()) {
            assertThrows(IOException.class, () -> publication.restoreOriginal(before.getProperty("id")));
        }
        assertEquals(before, receipt());
        assertEquals("new verifier", Files.readString(this.verifier));
    }

    @Test
    void recoveryRestoresOriginalAbsenceAndFinishesAfterObservedRestoration() throws Exception {
        Files.writeString(this.script, "old script");
        prepareMixed();
        Properties before = receipt();
        String id = before.getProperty("id");
        Path abandoned = this.verifier.resolveSibling(".publication-abandoned-" + id + "-verifier");
        // Durable rollback intent followed by a cut after the only file change.
        before.setProperty("phase", "ROLLING_BACK");
        before.setProperty("rollbackMember", "verifier");
        try (var output = Files.newOutputStream(receiptPath())) {
            before.store(output, null);
        }
        Files.createLink(abandoned, this.verifier);
        Files.delete(this.verifier);
        Object preserved = fileKey(abandoned);

        try (var publication = open()) {
            assertTrue(publication.restoreOriginal(id));
            assertFalse(publication.restoreOriginal(id));
        }
        assertFalse(Files.exists(this.verifier));
        assertEquals(preserved, fileKey(abandoned));
        before.setProperty("phase", "ROLLED_BACK");
        assertEquals(before, receipt());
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

    @Test
    void singlePublicationRetainsItsOriginalJobAndRejectsUnexpectedVerifier() throws Exception {
        try (var publication = open()) {
            publication.publish(this.script, staged(this.script, "new script"), null, null, 78);
            Properties original = receipt();
            assertEquals("78", original.getProperty("job"));
            assertEquals("", original.getProperty("verifierSha256"));
            assertTrue(publication.isAvailable(this.script));
            assertThrows(IOException.class, publication::admitVerification);

            Files.writeString(this.verifier, "unexpected verifier");
            assertThrows(IOException.class, () -> publication.requirePublished(this.script));
            assertThrows(IOException.class, () -> publication.retire(this.script));
            assertEquals(original, receipt());
        }
        assertEquals("new script", Files.readString(this.script));
        assertEquals("unexpected verifier", Files.readString(this.verifier));
    }

    @Test
    void legacyDispatchDocumentHoldsOriginalReceiptLessFiles() throws Exception {
        Files.writeString(this.script, "legacy script");
        Path document = this.verification.getParent().resolve(this.script.getFileName() + "_persistance");
        Files.writeString(document, "job.id=79");

        try (var publication = open()) {
            var failure = assertThrows(IOException.class,
                    () -> publication.adoptLegacy(this.script, UUID.randomUUID().toString(), 79));
            assertTrue(failure.getMessage().contains("dispatch is unresolved"));
            assertThrows(IOException.class, () -> publication.requireNewDownload(this.script, 80));
            assertThrows(IOException.class, () -> publication.retire(this.script));
        }
        assertEquals("legacy script", Files.readString(this.script));
        assertEquals("job.id=79", Files.readString(document));
    }

    @Test
    void singlePublicationInterruptedBeforeRenameCanRestoreOriginalAbsence() throws Exception {
        try (var publication = open()) {
            publication.prepare(this.script, staged(this.script, "new script"), null, null, 81);
            String id = receipt().getProperty("id");
            assertThrows(IOException.class, () -> publication.requirePublished(this.script));
            assertTrue(publication.restoreOriginal(id));
            assertEquals(id, receipt().getProperty("id"));
            assertEquals("ROLLED_BACK", receipt().getProperty("phase"));
            assertFalse(Files.exists(this.script));
            assertFalse(Files.exists(this.verifier));
        }
    }

    private SystemUpdatePublication open() throws IOException {
        return SystemUpdatePublication.open(this.verification, this.script.getFileName().toString());
    }

    private Properties receipt() throws IOException {
        Properties properties = new Properties();
        try (var bytes = Files.newInputStream(receiptPath())) {
            properties.load(bytes);
        }
        return properties;
    }

    private Path receiptPath() throws IOException {
        try (var paths = Files.list(this.verification)) {
            return paths.filter(p -> p.getFileName().toString().endsWith(".properties")).findFirst().orElseThrow();
        }
    }

    private void prepareMixed() throws IOException {
        try (var publication = open()) {
            Path candidate = staged(this.script, "new script");
            Path check = staged(this.verifier, "new verifier");
            publication.prepare(this.script, candidate, this.verifier, check, 44);
            Files.move(check, this.verifier, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path staged(Path destination, String content) throws IOException {
        return Files.writeString(Files.createTempFile(destination.getParent(), "stage-", ".partial"), content);
    }

    private static Object fileKey(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    }
}
