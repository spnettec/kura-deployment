/*******************************************************************************
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.core.deployment.download;

import java.io.IOException;
import java.nio.file.Path;
import org.eclipse.kura.internal.deployment.registry.DeploymentPackageRegistry;

/** Finish an issued archive/registry publication without invoking DeploymentAdmin or starting Main. */
public final class DeploymentPackagePublicationRecovery {
    private static final Path PACKAGES = Path.of("/opt/eclipse/kura/packages");

    private DeploymentPackagePublicationRecovery() {
    }

    public static void main(String[] arguments) {
        try {
            if (arguments.length != 1) {
                throw new IllegalArgumentException("Expected the SHA-256 of the original deployment publication receipt");
            }
            Path packages = SystemUpdatePublicationRecovery.requireLocalStore(PACKAGES);
            DeploymentPackageRegistry.recoverPublication(packages.resolve("dpa.properties"), packages, arguments[0]);
            System.out.println("RECONCILED");
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("Deployment publication recovery refused: " + e.getMessage());
            System.exit(1);
        }
    }
}
