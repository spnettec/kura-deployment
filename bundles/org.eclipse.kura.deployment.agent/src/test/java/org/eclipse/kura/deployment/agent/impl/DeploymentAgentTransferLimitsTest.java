/*******************************************************************************
 * Copyright (c) 2026 Contributors to the Eclipse Foundation
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0, available at
 * https://www.eclipse.org/legal/epl-2.0/
 * SPDX-License-Identifier: EPL-2.0
 ******************************************************************************/
package org.eclipse.kura.deployment.agent.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.eclipse.kura.system.SystemService;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class DeploymentAgentTransferLimitsTest {
    @TempDir Path directory;

    static Stream<Arguments> limits() {
        long defaultLimit = 25L * 1024 * 1024;
        return Stream.of(
                Arguments.of("within", "2000", 1999L, true, true),
                Arguments.of("exact", "2000", 2000L, true, true),
                Arguments.of("declared-over", "2000", 2001L, true, false),
                Arguments.of("chunked-over", "2000", 2001L, false, false),
                Arguments.of("chunked-exact", "2000", 2000L, false, true),
                Arguments.of("default", null, defaultLimit + 1, true, false),
                Arguments.of("invalid", "invalid", defaultLimit + 1, true, false),
                Arguments.of("negative", "-1", defaultLimit + 1, false, true),
                Arguments.of("zero-known", "0", 1L, true, false),
                Arguments.of("zero-chunked", "0", 1L, false, false),
                Arguments.of("zero-empty", "0", 0L, true, false),
                Arguments.of("maximum-long", Long.toString(Long.MAX_VALUE), 100L, true, true),
                Arguments.of("redirect-declared-over", "2000", 2001L, true, false),
                Arguments.of("redirect-chunked-over", "2000", 2001L, false, false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("limits")
    void enforcesTheLimitOnActualHttpTransfers(String scenario, String limit, long length,
            boolean contentLength, boolean accepted) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        var target = server.createContext("/target", exchange -> {
            exchange.sendResponseHeaders(200, contentLength ? (length == 0 ? -1 : length) : 0);
            byte[] buffer = new byte[8192];
            Arrays.fill(buffer, (byte) 'x');
            try (var body = exchange.getResponseBody()) {
                for (long left = length; left > 0;) {
                    int size = (int) Math.min(left, buffer.length);
                    body.write(buffer, 0, size);
                    left -= size;
                }
            } catch (IOException expectedWhenClientRejectsTheBody) {
                // A bounded client can close while this fixture is still sending.
            }
        });
        server.createContext("/package", exchange -> {
            if (scenario.startsWith("redirect-")) {
                exchange.getResponseHeaders().set("Location",
                        "http://localhost:" + server.getAddress().getPort() + "/target");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            } else {
                target.getHandler().handle(exchange);
            }
        });
        server.start();
        try {
            DeploymentAgent agent = new DeploymentAgent() {
                @Override protected File createDownloadFile() throws IOException {
                    return Files.createTempFile(directory, "download-", ".dp").toFile();
                }
            };
            Properties properties = new Properties();
            if (limit != null) properties.setProperty("file.transfer.size.max", limit);
            SystemService system = mock(SystemService.class);
            when(system.getProperties()).thenReturn(properties);
            agent.setSystemService(system);
            Method fetch = DeploymentAgent.class.getDeclaredMethod("getFileFromRemote", URL.class);
            fetch.setAccessible(true);
            URL url = URI.create("http://localhost:" + server.getAddress().getPort() + "/package").toURL();
            if (accepted) {
                File downloaded = (File) fetch.invoke(agent, url);
                assertEquals(length, Files.size(downloaded.toPath()), scenario);
                try (var body = Files.newInputStream(downloaded.toPath())) {
                    byte[] buffer = new byte[8192];
                    for (int size; (size = body.read(buffer)) >= 0;) {
                        for (int i = 0; i < size; i++) assertEquals((byte) 'x', buffer[i], scenario);
                    }
                }
            } else {
                InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                        () -> fetch.invoke(agent, url), scenario);
                assertInstanceOf(IOException.class, failure.getCause(), scenario);
                try (var files = Files.list(this.directory)) { assertEquals(0, files.count(), scenario); }
            }
        } finally {
            server.stop(0);
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
