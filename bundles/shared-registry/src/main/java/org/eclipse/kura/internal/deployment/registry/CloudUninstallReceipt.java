/* SPDX-License-Identifier: EPL-2.0 */
package org.eclipse.kura.internal.deployment.registry;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Properties;

public final class CloudUninstallReceipt extends CloudDeploymentReceipt {
    public CloudUninstallReceipt(String registry, String packages, long job, String name, String client,
            String requester, String publisher) throws IOException {
        super("uninstall", registry, packages, job, name, client, requester, publisher);
    }

    private Path registeredArchive(String url) throws IOException {
        Path archive = Path.of(URI.create(url));
        if (!archive.getParent().toRealPath().equals(this.packages)
                || !archive.getFileName().toString().endsWith(".dp")) {
            throw new IOException("Uninstall target is outside the registered package directory");
        }
        return this.packages.resolve(archive.getFileName());
    }

    public void issue(String url, String version, Charset charset) throws IOException {
        DeploymentPackageRegistry.withLock(this.registry, () -> {
            if (inspect() != Outcome.ABSENT || !Files.notExists(this.marker, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Original deployment receipt already exists");
            }
            Properties registryEntries = DeploymentPackageRegistry.read(this.registry, charset);
            if (!Objects.equals(url, registryEntries.getProperty(this.request.getProperty("name")))) {
                throw new IOException("Package registration changed before uninstall");
            }
            Properties fields = newClaim();
            fields.setProperty("version", version);
            if (url != null) {
                fields.setProperty("url", url);
                fields.setProperty("archive", ArchivePublication.identity(registeredArchive(url)));
            }
            publishClaim(fields);
        });
    }

    /** Called only after the original Felix call has returned (or both package and registration were absent). */
    public void complete(Charset charset) throws IOException {
        DeploymentPackageRegistry.withLock(this.registry, () -> {
            requireIssued();
            Properties fields = read(this.marker);
            String name = this.request.getProperty("name");
            Properties entries = DeploymentPackageRegistry.read(this.registry, charset);
            String url = fields.getProperty("url");
            if (!Objects.equals(url, entries.getProperty(name))) {
                throw new IOException("Package registration changed");
            }
            if (url != null) {
                Path archive = registeredArchive(url);
                if (!ArchivePublication.identity(archive).equals(fields.getProperty("archive"))) {
                    throw new IOException("Deployment archive changed");
                }
                entries.remove(name);
                DeploymentPackageRegistry.store(this.registry, entries);
                if (!entries.containsValue(url)) {
                    Files.deleteIfExists(archive);
                    ArchivePublication.sync(archive.toAbsolutePath().getParent());
                }
            }
            Files.move(this.marker, this.completed, ATOMIC_MOVE);
            ArchivePublication.sync(this.registry.getParent());
        });
    }
}
