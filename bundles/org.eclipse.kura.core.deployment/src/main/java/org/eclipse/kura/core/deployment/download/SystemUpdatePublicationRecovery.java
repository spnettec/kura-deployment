/*******************************************************************************
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.core.deployment.download;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Local operator entry point. Runs as the owner of the installed deployment store. */
public final class SystemUpdatePublicationRecovery {

    private static final Path STORE = Path.of("/opt/eclipse/kura/data/persistance/verification");
    private static final Pattern UID = Pattern.compile("(?m)^Uid:[ \\t]+([1-9][0-9]*)(?:[ \\t]+\\1){3}[ \\t]*$");

    private SystemUpdatePublicationRecovery() {
    }

    static Path requireLocalStore() throws IOException {
        return requireLocalStore(STORE);
    }

    static Path requireLocalStore(Path directory) throws IOException {
        Path store = directory.toRealPath();
        Matcher uid = UID.matcher(Files.readString(Path.of("/proc/self/status")));
        if (!uid.find() || Integer.parseInt(uid.group(1)) != (Integer) Files.getAttribute(store, "unix:uid")) {
            throw new IOException("Run this operation as the non-Root deployment store owner");
        }
        return store;
    }

    public static void main(String[] arguments) {
        try {
            if (arguments.length != 2 || !UUID.fromString(arguments[1]).toString().equals(arguments[1])) {
                throw new IllegalArgumentException("Expected the script basename and original publication UUID");
            }
            Path store = requireLocalStore();
            try (SystemUpdatePublication publication = SystemUpdatePublication.open(store, arguments[0])) {
                System.out.println(publication.restoreOriginal(arguments[1]) ? "ROLLED_BACK" : "ALREADY_ROLLED_BACK");
            }
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("SystemUpdate recovery refused: " + e.getMessage());
            System.exit(1);
        }
    }
}
