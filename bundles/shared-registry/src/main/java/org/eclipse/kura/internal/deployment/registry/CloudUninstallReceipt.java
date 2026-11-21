/* SPDX-License-Identifier: EPL-2.0 */
package org.eclipse.kura.internal.deployment.registry;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Properties;

/** A cloud uninstall which crossed the Felix dispatch boundary. Only the issuing worker can finish it. */
public final class CloudUninstallReceipt {
    public enum Outcome { ABSENT, UNKNOWN, COMPLETED }

    private static final String FORMAT = "cloud-uninstall-1";
    private final Path registry;
    private final Path packages;
    private final Path marker;
    private final Path completed;
    private final Properties request;
    private String issuedIdentity;

    public CloudUninstallReceipt(String registry, String packages, long job, String name, String client,
            String requester, String publisher) throws IOException {
        this.registry = DeploymentPackageRegistry.resolve(registry);
        this.packages = Path.of(packages).toRealPath();
        this.marker = ArchivePublication.receipt(this.registry);
        this.request = new Properties();
        this.request.setProperty("format", FORMAT);
        this.request.setProperty("job", Long.toString(job));
        this.request.setProperty("name", name);
        this.request.setProperty("client", Objects.toString(client, ""));
        this.request.setProperty("requester", Objects.toString(requester, ""));
        this.request.setProperty("publisher", Objects.toString(publisher, ""));
        // Scope numeric job identifiers to the issuing connection. The stored name must also match on lookup.
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String field : new String[] {"client", "requester", "publisher", "job"}) {
                byte[] bytes = this.request.getProperty(field).getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            this.completed = this.registry.resolveSibling("." + this.registry.getFileName() + ".uninstall-"
                    + HexFormat.of().formatHex(digest.digest()) + ".done");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Properties read(Path path) throws IOException {
        try {
            var attrs = Files.readAttributes(path, "unix:mode,nlink", NOFOLLOW_LINKS);
            if (((int) attrs.get("mode") & 0170000) != 0100000) {
                throw new IOException("Invalid receipt type");
            }
            var fields = new Properties();
            try (var in = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                byte[] bytes = in.readNBytes(65537);
                if (bytes.length > 65536) {
                    throw new IOException("Oversized deployment receipt");
                }
                fields.load(new ByteArrayInputStream(bytes));
            }
            if (FORMAT.equals(fields.getProperty("format")) && (((int) attrs.get("mode") & 07777) != 0600
                    || (int) attrs.get("nlink") != 1)) {
                throw new IOException("Uninstall receipt is not private");
            }
            return fields;
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Malformed deployment receipt", malformed);
        } catch (NoSuchFileException absent) {
            return null;
        }
    }

    private static void checkLayout(Properties fields, Path registry, Path packages) throws IOException {
        if (!registry.toString().equals(fields.getProperty("registry"))
                || !ArchivePublication.key(registry.getRoot()).equals(fields.getProperty("root"))
                || !ArchivePublication.key(registry.getParent()).equals(fields.getProperty("registryDirectory"))
                || !packages.toString().equals(fields.getProperty("packages"))
                || !ArchivePublication.key(packages).equals(fields.getProperty("packagesDirectory"))) {
            throw new IOException("Cloud uninstall receipt belongs to another installation");
        }
    }

    static Properties pending(Path registry, Path packages) throws IOException {
        Properties fields = read(ArchivePublication.receipt(registry));
        if (fields == null || !FORMAT.equals(fields.getProperty("format"))) {
            return null;
        }
        checkLayout(fields, registry, packages.toRealPath());
        return fields;
    }

    public Outcome inspect() throws IOException {
        // Check the issued name first so an atomic rename to the completed name cannot hide both.
        Properties active = pending(this.registry, this.packages);
        if (active != null && this.completed.getFileName().toString().equals(active.getProperty("completion"))) {
            verifyRequest(active);
            return Outcome.UNKNOWN;
        }
        Properties done = read(this.completed);
        if (done == null) {
            return Outcome.ABSENT;
        }
        checkLayout(done, this.registry, this.packages);
        verifyRequest(done);
        return Outcome.COMPLETED;
    }

    private void verifyRequest(Properties stored) throws IOException {
        if (!stored.entrySet().containsAll(this.request.entrySet())
                || !this.completed.getFileName().toString().equals(stored.getProperty("completion"))) {
            throw new IOException("Uninstall job does not match the original request");
        }
    }

    /** Bind the options for EXEC. GET needs only the original job, name and issuing connection. */
    public void bindExecutionOptions(String version, boolean reboot, int delay) {
        this.request.setProperty("requestedVersion", Objects.toString(version, ""));
        this.request.setProperty("reboot", Boolean.toString(reboot));
        this.request.setProperty("rebootDelay", Integer.toString(delay));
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
            if (inspect() != Outcome.ABSENT || !Files.notExists(this.marker, NOFOLLOW_LINKS)) {
                throw new IOException("Original deployment receipt already exists");
            }
            Properties registryEntries = DeploymentPackageRegistry.read(this.registry, charset);
            if (!Objects.equals(url, registryEntries.getProperty(this.request.getProperty("name")))) {
                throw new IOException("Package registration changed before uninstall");
            }
            Properties fields = new Properties();
            fields.putAll(this.request);
            fields.setProperty("registry", this.registry.toString());
            fields.setProperty("root", ArchivePublication.key(this.registry.getRoot()));
            fields.setProperty("registryDirectory", ArchivePublication.key(this.registry.getParent()));
            fields.setProperty("packages", this.packages.toString());
            fields.setProperty("packagesDirectory", ArchivePublication.key(this.packages));
            fields.setProperty("completion", this.completed.getFileName().toString());
            fields.setProperty("version", version);
            if (url != null) {
                fields.setProperty("url", url);
                fields.setProperty("archive", ArchivePublication.identity(registeredArchive(url)));
            }
            Path temp = Files.createTempFile(this.registry.getParent(), ".uninstall-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try {
                try (var out = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                    fields.store(Channels.newOutputStream(out), null);
                    out.force(true);
                }
                if (Files.size(temp) > 65536) {
                    throw new IOException("Oversized uninstall request");
                }
                Files.move(temp, this.marker, ATOMIC_MOVE);
                ArchivePublication.sync(this.registry.getParent());
                this.issuedIdentity = ArchivePublication.identity(this.marker);
            } finally {
                Files.deleteIfExists(temp);
            }
        });
    }

    /** Called only after the original Felix call has returned (or both package and registration were absent). */
    public void complete(Charset charset) throws IOException {
        DeploymentPackageRegistry.withLock(this.registry, () -> {
            if (this.issuedIdentity == null || !this.issuedIdentity.equals(ArchivePublication.identity(this.marker))
                    || inspect() != Outcome.UNKNOWN || !Files.notExists(this.completed, NOFOLLOW_LINKS)) {
                throw new IOException("Original uninstall claim changed");
            }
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
