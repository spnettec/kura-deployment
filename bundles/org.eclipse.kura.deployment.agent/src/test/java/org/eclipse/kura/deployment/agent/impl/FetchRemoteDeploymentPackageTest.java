/*******************************************************************************
 * Copyright (c) 2026 Eurotech and/or its affiliates and others
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0, available at
 * https://www.eclipse.org/legal/epl-2.0/
 * SPDX-License-Identifier: EPL-2.0
 ******************************************************************************/
package org.eclipse.kura.deployment.agent.impl;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.eclipse.kura.system.SystemService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.osgi.service.deploymentadmin.DeploymentAdmin;
import org.osgi.service.deploymentadmin.DeploymentException;

class FetchRemoteDeploymentPackageTest {
    @TempDir Path directory;
    private DeploymentAgent agent;
    private HttpServer server;
    private ExecutorService executor;
    private URL remote;
    private int status = 200;

    @BeforeEach
    void start() throws Exception {
        this.agent = new DeploymentAgent() {
            @Override protected File createDownloadFile() throws IOException {
                return Files.createTempFile(directory, "remote-", ".dp").toFile();
            }
        };
        var registry = DeploymentAgent.class.getDeclaredField("dpaConfPath");
        registry.setAccessible(true);
        registry.set(this.agent, this.directory.resolve("dpa.properties").toString());
        Properties properties = new Properties();
        properties.setProperty("file.transfer.size.max", "-1");
        SystemService system = mock(SystemService.class);
        when(system.getProperties()).thenReturn(properties);
        this.agent.setSystemService(system);
        this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(this.executor);
        this.server.createContext("/package", exchange -> {
            byte[] bytes = "deployment package content".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(this.status, bytes.length);
            try (var body = exchange.getResponseBody()) { body.write(bytes); }
        });
        this.server.start();
        this.remote = URI.create("http://localhost:" + this.server.getAddress().getPort() + "/package").toURL();
    }

    @AfterEach
    void stop() throws InterruptedException {
        this.server.stop(0);
        this.executor.shutdownNow();
        this.executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void removesTempFileWhenServerRespondsWithError() throws Exception {
        this.status = 500;
        assertThrows(IOException.class, () -> invoke("getFileFromRemote", URL.class, this.remote));
        assertNoRemoteFiles();
    }

    @Test
    void removesTempFileWhenInstallationOfDownloadedPackageFails() throws Exception {
        failingDeploymentAdmin();
        assertThrows(DeploymentException.class,
                () -> install(this.remote.toString()));
        assertNoRemoteFiles();
    }

    @Test
    void keepsLocalPackageWhenInstallationFails() throws Exception {
        Path local = this.directory.resolve("local.dp");
        Files.writeString(local, "local deployment package");
        failingDeploymentAdmin();
        assertThrows(DeploymentException.class,
                () -> install(local.toUri().toString()));
        assertTrue(Files.exists(local));
        assertEquals("local deployment package", Files.readString(local));
    }

    private void failingDeploymentAdmin() throws Exception {
        DeploymentAdmin admin = mock(DeploymentAdmin.class);
        doThrow(new DeploymentException(DeploymentException.CODE_OTHER_ERROR)).when(admin).installDeploymentPackage(any());
        this.agent.setDeploymentAdmin(admin);
    }

    private Object invoke(String name, Class<?> type, Object value) throws Throwable {
        var method = DeploymentAgent.class.getDeclaredMethod(name, type);
        method.setAccessible(true);
        try { return method.invoke(this.agent, value); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }

    private void install(String url) throws Throwable {
        var method = DeploymentAgent.class.getDeclaredMethod("installDeploymentPackageInternal", String.class,
                boolean.class);
        method.setAccessible(true);
        try {
            method.invoke(this.agent, url, false);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private void assertNoRemoteFiles() throws IOException {
        try (var files = Files.list(this.directory)) { assertEquals(0, files.count()); }
    }

    @Test
    void doesNotInstallAnOversizeRemotePackage() throws Exception {
        Properties properties = new Properties();
        properties.setProperty("file.transfer.size.max", "1");
        SystemService system = mock(SystemService.class);
        when(system.getProperties()).thenReturn(properties);
        this.agent.setSystemService(system);
        DeploymentAdmin admin = mock(DeploymentAdmin.class);
        this.agent.setDeploymentAdmin(admin);
        assertThrows(IOException.class,
                () -> install(this.remote.toString()));
        verify(admin, never()).installDeploymentPackage(any());
        assertNoRemoteFiles();
    }

}
