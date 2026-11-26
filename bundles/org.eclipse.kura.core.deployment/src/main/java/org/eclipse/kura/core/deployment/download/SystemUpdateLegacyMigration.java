/*******************************************************************************
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.core.deployment.download;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/** Enrolls receipt-less, locally attested SystemUpdate downloads without replacing their files. */
public final class SystemUpdateLegacyMigration {

    private SystemUpdateLegacyMigration() {
    }

    public static void main(String[] arguments) {
        try {
            if (arguments.length != 3 || !UUID.fromString(arguments[0]).toString().equals(arguments[0])) {
                throw new IllegalArgumentException("Expected the approval UUID, original job ID and canonical script path");
            }
            long job = Long.parseLong(arguments[1]);
            if (!Long.toString(job).equals(arguments[1])) {
                throw new IllegalArgumentException("Invalid original job ID");
            }
            Path script = Path.of(arguments[2]);
            if (!script.isAbsolute() || script.getFileName() == null || !script.equals(script.normalize())) {
                throw new IllegalArgumentException("Invalid canonical script path");
            }
            try (var publication = SystemUpdatePublication.open(SystemUpdatePublicationRecovery.requireLocalStore(),
                    script.getFileName().toString())) {
                boolean adopted = publication.adoptLegacy(script, arguments[0], job);
                System.out.println(adopted ? "ADOPTED" : "ALREADY_ADOPTED");
            }
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("Legacy SystemUpdate migration refused: " + e.getMessage());
            System.exit(1);
        }
    }
}
