/*******************************************************************************
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.internal.hook.file.move;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

import java.io.EOFException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.eclipse.kura.core.deployment.hook.DeploymentRequestContext;
import org.eclipse.kura.core.deployment.hook.DeploymentHookOutcomeUncertainException;
import org.eclipse.kura.deployment.hook.RequestContext;
import org.eclipse.kura.internal.hook.file.move.FileMoveDeploymentHookOptions.Mode;

final class ProtectedFileMove {

    private static final Path DESTINATIONS = Path.of("/opt/eclipse/kura-deployment-files");
    private static final Path SOCKET = Path.of("/opt/eclipse/kura-filemove-socket/control.sock");
    private static final Pattern TARGET = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final long MAX_SIZE = 64L * 1024 * 1024;
    private static final long IO_TIMEOUT = TimeUnit.SECONDS.toNanos(20);

    private ProtectedFileMove() {
    }

    static boolean handle(RequestContext context, Path source, Path destination, FileMoveDeploymentHookOptions options)
            throws IOException, DeploymentHookOutcomeUncertainException {
        Path normalized = destination.normalize();
        if (!normalized.startsWith(DESTINATIONS)) {
            return false;
        }
        if (!destination.equals(normalized) || !DESTINATIONS.equals(normalized.getParent())
                || !TARGET.matcher(normalized.getFileName().toString()).matches()
                || !(context instanceof DeploymentRequestContext request)) {
            throw new IOException("Protected FileMove requires an exact destination and original deployment job");
        }
        var before = Files.readAttributes(source, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.fileKey() == null || before.size() > MAX_SIZE) {
            throw new IOException("Protected FileMove requires an identifiable, bounded regular download");
        }
        verifySocket();
        String header = "%s %d %s %d %s %d\n".formatted("PUBLISH1", request.getJobId(), options.getMode(),
                options.shouldOverwrite() ? 1 : 0, normalized.getFileName(), before.size());
        publish(source, header, before.size());
        if (options.getMode() == Mode.MOVE) {
            try {
                removeOriginal(source, before);
            } catch (IOException e) {
                throw new DeploymentHookOutcomeUncertainException(e);
            }
        }
        return true;
    }

    private static void verifySocket() throws IOException {
        for (Path path = SOCKET.getParent(); path != null; path = path.getParent()) {
            var inode = Files.readAttributes(path, "unix:mode,uid", NOFOLLOW_LINKS);
            int mode = (int) inode.get("mode");
            if ((int) inode.get("uid") != 0 || (mode & 0170022) != 0040000) {
                throw new IOException("Protected FileMove socket directory is not Root-owned");
            }
        }
        var inode = Files.readAttributes(SOCKET, "unix:mode,uid", NOFOLLOW_LINKS);
        if ((int) inode.get("uid") != 0 || ((int) inode.get("mode") & 0170000) != 0140000) {
            throw new IOException("Protected FileMove socket is not Root-owned");
        }
    }

    private static void publish(Path source, String header, long size)
            throws IOException, DeploymentHookOutcomeUncertainException {
        boolean transferStarted = false;
        try (var selector = Selector.open(); var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
                var sourceFile = FileChannel.open(source, READ, NOFOLLOW_LINKS)) {
            channel.configureBlocking(false);
            channel.register(selector, 0);
            if (!channel.connect(UnixDomainSocketAddress.of(SOCKET))) {
                long deadline = System.nanoTime() + IO_TIMEOUT;
                do {
                    await(channel, selector, SelectionKey.OP_CONNECT, deadline);
                } while (!channel.finishConnect());
            }
            write(channel, selector, ByteBuffer.wrap(header.getBytes(StandardCharsets.US_ASCII)));
            String admitted = readReply(channel, selector);
            if ("UNKNOWN".equals(admitted)) {
                throw new DeploymentHookOutcomeUncertainException(new IOException(admitted));
            }
            if (!"READY".equals(admitted)) {
                throw new IOException("Protected FileMove admission returned " + admitted);
            }
            transferStarted = true;
            var chunk = ByteBuffer.allocate(64 * 1024);
            long sent = 0;
            while (sent < size) {
                chunk.clear().limit((int) Math.min(chunk.capacity(), size - sent));
                int count = sourceFile.read(chunk);
                if (count < 0) {
                    throw new IOException("The downloaded source changed during protected FileMove");
                }
                write(channel, selector, chunk.flip());
                sent += count;
            }
            if (sourceFile.read(chunk.clear()) != -1) {
                throw new IOException("The downloaded source grew during protected FileMove");
            }
            channel.shutdownOutput();
            String result = readReply(channel, selector);
            transferStarted = false;
            if ("UNKNOWN".equals(result)) {
                throw new DeploymentHookOutcomeUncertainException(new IOException(result));
            }
            if (!"APPLIED".equals(result)) {
                throw new IOException("Protected FileMove returned " + result);
            }
        } catch (IOException e) {
            if (transferStarted) {
                throw new DeploymentHookOutcomeUncertainException(e);
            }
            throw e;
        }
    }

    private static String readReply(SocketChannel channel, Selector selector) throws IOException {
        var response = ByteBuffer.allocate(32);
        long deadline = System.nanoTime() + IO_TIMEOUT;
        while (response.hasRemaining()) {
            int read = channel.read(response);
            if (read == -1) {
                throw new EOFException("Protected FileMove reply was lost");
            }
            if (read == 0) {
                await(channel, selector, SelectionKey.OP_READ, deadline);
            } else if (response.get(response.position() - 1) == '\n') {
                String value = new String(response.array(), 0, response.position() - 1, StandardCharsets.US_ASCII);
                if (!value.matches("[A-Z_]+")) {
                    throw new IOException("Invalid protected FileMove reply");
                }
                return value;
            }
        }
        throw new IOException("Invalid protected FileMove reply length");
    }

    private static void write(SocketChannel channel, Selector selector, ByteBuffer bytes) throws IOException {
        long deadline = System.nanoTime() + IO_TIMEOUT;
        while (bytes.hasRemaining()) {
            if (channel.write(bytes) == 0) {
                await(channel, selector, SelectionKey.OP_WRITE, deadline);
            }
        }
    }

    private static void await(SocketChannel channel, Selector selector, int operation, long deadline) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
            throw new IOException("Protected FileMove socket deadline elapsed");
        }
        channel.keyFor(selector).interestOps(operation);
        selector.select(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
        selector.selectedKeys().clear();
    }

    private static boolean original(Path source, BasicFileAttributes expected) throws IOException {
        var actual = Files.readAttributes(source, BasicFileAttributes.class, NOFOLLOW_LINKS);
        return actual.isRegularFile() && Objects.equals(expected.fileKey(), actual.fileKey())
                && expected.size() == actual.size() && expected.lastModifiedTime().equals(actual.lastModifiedTime());
    }

    private static void removeOriginal(Path source, BasicFileAttributes expected) throws IOException {
        if (!original(source, expected)) {
            throw new IOException("Protected FileMove committed; the original source changed before removal");
        }
        Path recovery = Files.createTempDirectory(source.getParent(), ".kura-filemove-");
        Path held = recovery.resolve("source");
        try {
            Files.move(source, held, StandardCopyOption.ATOMIC_MOVE);
            if (!original(held, expected)) {
                Files.createLink(source, held);
                Files.delete(held);
                throw new IOException("Protected FileMove committed; a different source was preserved");
            }
            Files.delete(held);
            try (var directory = FileChannel.open(source.getParent(), READ)) {
                directory.force(true);
            }
        } finally {
            if (Files.notExists(held, NOFOLLOW_LINKS)) {
                Files.delete(recovery);
            }
        }
    }
}
