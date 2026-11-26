/* SPDX-License-Identifier: EPL-2.0 */
package org.eclipse.kura.internal.deployment.registry;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.zip.ZipException;

/** Keep the exact package passed to Felix and its job until archive publication is durable. */
public final class CloudInstallReceipt extends CloudDeploymentReceipt {
    private Path input;
    private Path staged;

    public CloudInstallReceipt(String registry, String packages, long job, String name, String client,
            String requester, String publisher) throws IOException {
        super("install", registry, packages, job, name, client, requester, publisher);
    }

    public Path issue(Path source) throws IOException {
        DeploymentPackageRegistry.withLock(this.registry, () -> {
            if (inspect() != Outcome.ABSENT || !Files.notExists(this.marker, NOFOLLOW_LINKS)) {
                throw new IOException("Original deployment receipt already exists");
            }
            this.input = source.toAbsolutePath().getParent().toRealPath().resolve(source.getFileName());
            String original = ArchivePublication.identity(this.input);
            if ("absent".equals(original)) {
                throw new IOException("Deployment download is absent");
            }
            this.staged = DeploymentPackageRegistry.stageArchive(this.input, this.packages.resolve("input.dp"), true);
            try {
                var fields = newClaim();
                fields.setProperty("input", this.input.toString());
                fields.setProperty("inputIdentity", original);
                fields.setProperty("issuedRegistry", ArchivePublication.identity(this.registry));
                fields.setProperty("stagedArchive", this.staged.getFileName().toString());
                fields.setProperty("inputCopy", ArchivePublication.identity(this.staged));
                String target = targetName(this.staged);
                if (target != null) {
                    fields.setProperty("targetName", target);
                }
                if (!original.equals(ArchivePublication.identity(this.input)) || Files.mismatch(this.input, this.staged) != -1) {
                    throw new IOException("Deployment download changed before dispatch");
                }
                ArchivePublication.sync(this.packages);
                publishClaim(fields);
            } finally {
                if (Files.notExists(this.marker, NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(this.staged);
                }
            }
        });
        return this.staged;
    }

    private static String targetName(Path archive) throws IOException {
        try (var jar = new JarFile(archive.toFile())) {
            var manifest = jar.getManifest();
            if (manifest != null) {
                String header = manifest.getMainAttributes().getValue("DeploymentPackage-SymbolicName");
                if (header != null) {
                    return header.split(";", 2)[0].trim();
                }
            }
        } catch (ZipException malformed) {
            // Felix owns package validation. Without a manifest, no startup package can be exempted.
        }
        return null;
    }

    public void complete(String name, Path destination, Charset charset) throws IOException {
        DeploymentPackageRegistry.withLock(this.registry, () -> {
            requireIssued();
            Properties job = read(this.marker);
            if (!destination.toAbsolutePath().getParent().toRealPath().equals(this.packages)
                    || !destination.getFileName().toString().endsWith(".dp")
                    || !ArchivePublication.identity(this.registry).equals(job.getProperty("issuedRegistry"))
                    || !ArchivePublication.identity(this.input).equals(job.getProperty("inputIdentity"))
                    || !ArchivePublication.identity(this.staged).equals(job.getProperty("inputCopy"))
                    || !name.equals(job.getProperty("targetName", name))) {
                throw new IOException("Installed package or original input changed");
            }
            Properties entries = DeploymentPackageRegistry.read(this.registry, charset);
            String url = "file:" + destination;
            boolean registered = url.equals(entries.setProperty(name, url));
            boolean same = Files.exists(destination) && Files.isSameFile(this.input, destination);
            if (!same && !registered) {
                Path nextRegistry;
                try {
                    nextRegistry = DeploymentPackageRegistry.stageRegistry(this.registry, entries);
                } catch (IOException failure) {
                    // Keep the established first-install recovery archive without replacing a retained one.
                    if (Files.notExists(destination, NOFOLLOW_LINKS)) {
                        DeploymentPackageRegistry.publishArchive(this.staged, destination, true);
                    }
                    throw failure;
                }
                try {
                    ArchivePublication.prepare(this.registry, destination, nextRegistry, this.staged, job);
                } catch (IOException failure) {
                    if (!ArchivePublication.returned(read(this.marker))) {
                        Files.deleteIfExists(nextRegistry);
                    }
                    throw failure;
                }
                ArchivePublication.recover(this.registry, this.packages);
            } else {
                if (!same) {
                    Files.move(this.staged, destination, ATOMIC_MOVE, REPLACE_EXISTING);
                } else {
                    Files.delete(this.staged);
                }
                ArchivePublication.sync(this.packages);
                if (!registered) {
                    DeploymentPackageRegistry.store(this.registry, entries);
                }
                Files.move(this.marker, this.completed, ATOMIC_MOVE);
                ArchivePublication.sync(this.registry.getParent());
            }
            if (!same && ArchivePublication.identity(this.input).equals(job.getProperty("inputIdentity"))) {
                Files.delete(this.input);
            }
        });
    }
}
