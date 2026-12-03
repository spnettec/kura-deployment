/*******************************************************************************
 * Copyright (c) 2018, 2022 Eurotech and/or its affiliates and others
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *  Eurotech
 *  3 PORT d.o.o.
 ******************************************************************************/
package org.eclipse.kura.core.deployment.install;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.eclipse.kura.KuraException;
import org.eclipse.kura.internal.deployment.registry.CloudDeploymentReceipt.Outcome;
import org.eclipse.kura.internal.deployment.registry.DeploymentPackageRegistry;
import org.eclipse.kura.cloudconnection.publisher.CloudNotificationPublisher;
import org.eclipse.kura.core.deployment.CloudDeploymentHandlerV2;
import org.eclipse.kura.core.deployment.InstallStatus;
import org.eclipse.kura.core.deployment.download.SystemUpdateExecution;
import org.eclipse.kura.core.deployment.download.SystemUpdatePublication;
import org.eclipse.kura.core.testutil.TestUtil;
import org.eclipse.kura.message.KuraResponsePayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.osgi.framework.Version;
import org.osgi.service.deploymentadmin.DeploymentAdmin;
import org.osgi.service.deploymentadmin.DeploymentException;
import org.osgi.service.deploymentadmin.DeploymentPackage;

public class InstallImplTest {

    @TempDir
    Path tempDir;

    private Object install(InstallImpl installer, File input) throws Throwable {
        var options = new DeploymentPackageInstallOptions("test-request", "1.0.0");
        options.setJobId(1L);
        return TestUtil.invokePrivate(installer, "installDeploymentPackageInternal", input, installer.installReceipt(options));
    }

    @Test
    public void testGetDeployedPackagesError() {
        CloudDeploymentHandlerV2 callbackMock = mock(CloudDeploymentHandlerV2.class);
        String kuraDataDir = this.tempDir.toString();

        InstallImpl ii = new InstallImpl(callbackMock, kuraDataDir);
        ii.setDpaConfPath(this.tempDir.resolve("dpagdpe.properties").toString());

        Properties packages = ii.getDeployedPackages();

        assertTrue(packages.isEmpty(), "Should be empty");
    }

    @Test
    public void testGetDeployedPackages() throws IOException {
        String dpaConfPath = this.tempDir.resolve("dpagdp.properties").toString();
        File f = new File(dpaConfPath);
        FileWriter fw = new FileWriter(f);
        fw.write("a=b");
        fw.close();

        CloudDeploymentHandlerV2 callbackMock = mock(CloudDeploymentHandlerV2.class);
        String kuraDataDir = this.tempDir.toString();

        InstallImpl ii = new InstallImpl(callbackMock, kuraDataDir);
        ii.setDpaConfPath(dpaConfPath);

        Properties packages = ii.getDeployedPackages();

        f.delete();

        assertFalse(packages.isEmpty(), "Should not be empty");
    }

    @Test
    public void testInstallDpSuccessMessage() throws KuraException, DeploymentException, IOException {
        CloudDeploymentHandlerV2 callbackMock = mock(CloudDeploymentHandlerV2.class);
        String kuraDataDir = this.tempDir.toString();
        InstallImpl ii = new InstallImpl(callbackMock, kuraDataDir);
        ii.setPackagesPath(kuraDataDir);

        DeploymentAdmin mockDeploymentAdmin = mock(DeploymentAdmin.class);
        DeploymentPackage dpMock = mock(DeploymentPackage.class);
        when(dpMock.getName()).thenReturn("dpname");
        when(dpMock.getVersion()).thenReturn(new Version("7.3.57"));
        when(mockDeploymentAdmin.installDeploymentPackage(Mockito.any())).thenReturn(dpMock);
        ii.setDeploymentAdmin(mockDeploymentAdmin);
        ii.setDpaConfPath(this.tempDir.resolve("dpa.properties").toString());

        final String clientId = "clientid";
        final long jobid = 1234;

        DeploymentPackageInstallOptions options = new DeploymentPackageInstallOptions("dpname", "7.3.57");
        options.setClientId(clientId);
        options.setJobId(jobid);
        options.setReboot(true);
        options.setRebootDelay(250);

        String dpFineName = this.tempDir.resolve("dp.dp").toString();
        File dpFile = new File(dpFineName);
        assertTrue(dpFile.createNewFile());

        doAnswer(new Answer<Object>() {

            @Override
            public Object answer(InvocationOnMock invocation) throws Throwable {
                Object[] arguments = invocation.getArguments();
                KuraInstallPayload kp = (KuraInstallPayload) arguments[1];

                assertEquals(clientId, kp.getClientId(), "");
                assertEquals(InstallStatus.COMPLETED.getStatusString(), kp.getInstallStatus(), "");
                assertEquals(100, kp.getInstallProgress(), "");
                assertEquals(jobid, kp.getJobId().longValue(), "");

                return null;
            }
        }).when(callbackMock).publishMessage(eq(options), Mockito.any(), eq(InstallImpl.RESOURCE_INSTALL));

        ii.installDp(options, dpFile);
        verify(mockDeploymentAdmin).installDeploymentPackage(any());
        assertTrue(this.tempDir.resolve("dpname_7.3.57.dp").toFile().isFile());
        assertEquals("file:" + this.tempDir.resolve("dpname_7.3.57.dp"), ii.getDeployedPackages().getProperty("dpname"));

        verify(callbackMock, times(1)).publishMessage(eq(options), Mockito.any(),
                eq(InstallImpl.RESOURCE_INSTALL));
        verify(callbackMock).rebootAfterDeployment(250);
    }

    @Test
    public void testDispatchedFelixFailureRemainsUnknown() throws Throwable {
        CloudDeploymentHandlerV2 callbackMock = mock(CloudDeploymentHandlerV2.class);
        String kuraDataDir = this.tempDir.toString();
        InstallImpl ii = new InstallImpl(callbackMock, kuraDataDir);

        ii.setDpaConfPath(this.tempDir.resolve("dpa.properties").toString());
        DeploymentAdmin deploymentAdminMock = mock(DeploymentAdmin.class);
        ii.setDeploymentAdmin(deploymentAdminMock);

        ii.setPackagesPath(kuraDataDir);

        File persDir = new File(kuraDataDir, "persistance");
        persDir.mkdirs();
        File veriDir = new File(persDir, "verification");
        veriDir.mkdirs();

        final String clientId = "clientid";
        final long jobid = 1234;

        DeploymentPackageInstallOptions options = new DeploymentPackageInstallOptions("dpname", "7.3.57");
        options.setClientId(clientId);
        options.setJobId(jobid);

        String dpFineName = this.tempDir.resolve("dp.dp").toString();
        File dpFile = new File(dpFineName);
        dpFile.createNewFile();

        when(deploymentAdminMock.installDeploymentPackage(any()))
                .thenThrow(new DeploymentException(DeploymentException.CODE_OTHER_ERROR, "test"));

        doAnswer(new Answer<Object>() {

            @Override
            public Object answer(InvocationOnMock invocation) throws Throwable {
                Object[] arguments = invocation.getArguments();
                KuraInstallPayload kp = (KuraInstallPayload) arguments[1];

                assertEquals(clientId, kp.getClientId(), "");
                assertEquals(0, kp.getInstallProgress(), "");
                assertEquals(InstallStatus.UNKNOWN.getStatusString(), kp.getInstallStatus(), "");
                assertEquals(jobid, kp.getJobId().longValue(), "");

                return null;
            }
        }).when(callbackMock).publishMessage(eq(options), Mockito.any(), eq(InstallImpl.RESOURCE_INSTALL));

        ii.installDp(options, dpFile);

        verify(callbackMock, times(1)).publishMessage(eq(options), Mockito.any(),
                eq(InstallImpl.RESOURCE_INSTALL));

        veriDir.delete();
        persDir.delete();
        dpFile.delete();
    }

    @Test
    void failedReplacementPreservesRegisteredArchive() throws Throwable {
        Path packages = this.tempDir;
        Path source = Files.writeString(packages.resolve("incoming.dp"), "candidate");
        Path archive = Files.writeString(packages.resolve("example_1.0.0.dp"), "original");
        Path registry = Files.writeString(packages.resolve("dpa.properties"), "example=file:" + archive + "\n");
        InstallImpl target = new InstallImpl(mock(CloudDeploymentHandlerV2.class), this.tempDir.toString());
        target.setPackagesPath(packages.toString());
        target.setDpaConfPath(registry.toString());
        DeploymentAdmin admin = mock(DeploymentAdmin.class);
        target.setDeploymentAdmin(admin);
        DeploymentPackage dp = mock(DeploymentPackage.class);
        when(dp.getName()).thenReturn("example");
        when(dp.getVersion()).thenReturn(new Version("1.0.0"));
        when(admin.installDeploymentPackage(any())).thenAnswer(invocation -> {
            Files.delete(source);
            return dp;
        });

        assertThrows(IOException.class,
                () -> install(target, source.toFile()));
        assertEquals("original", Files.readString(archive));
        assertEquals("example=file:" + archive + "\n", Files.readString(registry));
    }

    @Test
    void unavailableRegistryPreservesBothArchivesAfterFelixReturns() throws Throwable {
        Path source = Files.writeString(this.tempDir.resolve("incoming.dp"), "candidate");
        Path archive = Files.writeString(this.tempDir.resolve("example_1.0.0.dp"), "existing archive");
        String rows = "example=file:/older.dp\nother=file:/unchanged.dp\n";
        Path registry = Files.writeString(this.tempDir.resolve("dpa.properties"), rows);
        Path original = Files.createLink(this.tempDir.resolve("retained.properties"), registry);
        InstallImpl target = new InstallImpl(mock(CloudDeploymentHandlerV2.class), this.tempDir.toString());
        target.setPackagesPath(this.tempDir.toString());
        target.setDpaConfPath(registry.toString());
        DeploymentAdmin admin = mock(DeploymentAdmin.class);
        target.setDeploymentAdmin(admin);
        DeploymentPackage dp = mock(DeploymentPackage.class);
        when(dp.getName()).thenReturn("example");
        when(dp.getVersion()).thenReturn(new Version("1.0.0"));
        when(admin.installDeploymentPackage(any())).thenReturn(dp);

        assertThrows(IOException.class,
                () -> install(target, source.toFile()));
        verify(admin).installDeploymentPackage(any());
        assertEquals("candidate", Files.readString(source));
        assertEquals("existing archive", Files.readString(archive));
        assertEquals(rows, Files.readString(registry));
        assertTrue(Files.isSameFile(original, registry));
    }

    @Test
    void firstPublicationCreatesTheSharedPackageAndRegistryDirectory() throws Exception {
        Path directory = this.tempDir.resolve("packages");
        Path registry = directory.resolve("dpa.properties");
        Path source = Files.writeString(this.tempDir.resolve("source.dp"), "initial archive");
        Path destination = directory.resolve("example_1.0.0.dp");
        DeploymentPackageRegistry.registerArchive(registry.toString(), StandardCharsets.ISO_8859_1, "example", source, destination, false);

        assertEquals("initial archive", Files.readString(destination));
        assertFalse(Files.exists(source));
        Properties rows = new Properties();
        try (var in = Files.newInputStream(registry)) {
            rows.load(in);
        }
        assertEquals("file:" + destination, rows.getProperty("example"));
    }

    @Test
    void existingArchiveThroughDirectoryAliasSurvivesInstallation() throws Throwable {
        Path packages = Files.createDirectory(this.tempDir.resolve("packages"));
        Path alias = Files.createSymbolicLink(this.tempDir.resolve("installed"), packages);
        Path archive = Files.writeString(packages.resolve("example_1.0.0.dp"), "registered archive");
        InstallImpl target = new InstallImpl(mock(CloudDeploymentHandlerV2.class), this.tempDir.toString());
        target.setPackagesPath(alias.toString());
        target.setDpaConfPath(this.tempDir.resolve("dpa.properties").toString());
        DeploymentAdmin admin = mock(DeploymentAdmin.class);
        target.setDeploymentAdmin(admin);
        DeploymentPackage dp = mock(DeploymentPackage.class);
        when(dp.getName()).thenReturn("example");
        when(dp.getVersion()).thenReturn(new Version("1.0.0"));
        when(admin.installDeploymentPackage(any())).thenReturn(dp);

        assertSame(dp, install(target, archive.toFile()));
        assertEquals("registered archive", Files.readString(archive));
    }

    @Test
    public void testInstallDeploymentPackageInternal() throws Throwable {
        CloudDeploymentHandlerV2 callbackMock = mock(CloudDeploymentHandlerV2.class);
        String kuraDataDir = this.tempDir.toString();
        InstallImpl ii = new InstallImpl(callbackMock, kuraDataDir);

        DeploymentAdmin deploymentAdminMock = mock(DeploymentAdmin.class);
        ii.setDeploymentAdmin(deploymentAdminMock);

        ii.setPackagesPath(kuraDataDir);

        ii.setDpaConfPath(this.tempDir.resolve("dpa.properties").toString());

        File persDir = new File(kuraDataDir, "persistance");
        persDir.mkdirs();
        File veriDir = new File(persDir, "verification");
        veriDir.mkdirs();

        String dpFineName = this.tempDir.resolve("dp.dp").toString();
        File dpFile = new File(dpFineName);
        dpFile.createNewFile();

        DeploymentPackage dpMock = mock(DeploymentPackage.class);
        when(dpMock.getName()).thenReturn("dp");
        when(dpMock.getVersion()).thenReturn(new Version("1.0.0"));
        when(deploymentAdminMock.installDeploymentPackage(any())).thenReturn(dpMock);

        Object dp = install(ii, dpFile);

        veriDir.delete();
        persDir.delete();
        dpFile.delete();

        verify(deploymentAdminMock, times(1)).installDeploymentPackage(any());

        assertEquals(dpMock, dp, "Should return our dp");
    }

    @Test
    public void testInstallDeploymentPackageInternalAddToConfig() throws Throwable {
        CloudDeploymentHandlerV2 callbackMock = mock(CloudDeploymentHandlerV2.class);
        String kuraDataDir = this.tempDir.toString();
        InstallImpl ii = new InstallImpl(callbackMock, kuraDataDir);

        DeploymentAdmin deploymentAdminMock = mock(DeploymentAdmin.class);
        ii.setDeploymentAdmin(deploymentAdminMock);

        ii.setPackagesPath(kuraDataDir);

        File pkgDir = new File(kuraDataDir, "packages");
        pkgDir.mkdirs();

        String dpFineName = this.tempDir.resolve("dp.dp").toString();
        File dpFile = new File(dpFineName);
        dpFile.createNewFile();

        DeploymentPackage dpMock = mock(DeploymentPackage.class);
        when(deploymentAdminMock.installDeploymentPackage(any())).thenReturn(dpMock);

        when(dpMock.getName()).thenReturn("dpname");
        when(dpMock.getVersion()).thenReturn(new Version("1.0.0"));

        ii.setDpaConfPath(this.tempDir.resolve("dpa.properties").toString());
        ii.setPackagesPath(pkgDir.getCanonicalPath());

        Object dp = install(ii, dpFile);

        verify(deploymentAdminMock, times(1)).installDeploymentPackage(any());

        assertEquals(dpMock, dp, "Should return our dp");
        assertFalse(dpFile.exists(), "File should have been deleted");

        File persDir = new File(kuraDataDir, "persistance");
        File veriDir = new File(persDir, "verification");
        assertTrue(persDir.exists(), "Directory should have been created");
        assertTrue(veriDir.exists(), "Directory should have been created");

        veriDir.delete();
        persDir.delete();
        pkgDir.delete();
    }

    @Test
    public void testInstallInProgressSyncMessage() {
        CloudDeploymentHandlerV2 callbackMock = mock(CloudDeploymentHandlerV2.class);
        String kuraDataDir = this.tempDir.toString();

        InstallImpl ii = new InstallImpl(callbackMock, kuraDataDir);

        String dpName = "dpname";
        String dpVersion = "7.3.57";
        DeploymentPackageInstallOptions options = new DeploymentPackageInstallOptions(dpName, dpVersion);
        ii.setOptions(options);

        KuraResponsePayload respPayload = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);

        ii.installInProgressSyncMessage(respPayload);

        assertNotNull(respPayload.getTimestamp());
        assertEquals(dpName, respPayload.getMetric(KuraInstallPayload.METRIC_DP_NAME));
        assertEquals(dpVersion, respPayload.getMetric(KuraInstallPayload.METRIC_DP_VERSION));
        assertEquals(InstallStatus.IN_PROGRESS.getStatusString(),
                respPayload.getMetric(KuraInstallPayload.METRIC_INSTALL_STATUS));
    }

    @Test
    public void testInstallIdleSyncMessage() {
        CloudDeploymentHandlerV2 callbackMock = mock(CloudDeploymentHandlerV2.class);
        String kuraDataDir = this.tempDir.toString();

        InstallImpl ii = new InstallImpl(callbackMock, kuraDataDir);

        String dpName = "dpname";
        String dpVersion = "7.3.57";
        DeploymentPackageInstallOptions options = new DeploymentPackageInstallOptions(dpName, dpVersion);
        ii.setOptions(options);

        KuraResponsePayload respPayload = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);

        ii.installIdleSyncMessage(respPayload);

        assertNotNull(respPayload.getTimestamp());
        assertEquals(InstallStatus.IDLE.getStatusString(),
                respPayload.getMetric(KuraInstallPayload.METRIC_INSTALL_STATUS));
    }

    @Test
    public void testUnapprovedVerifierLeavesExistingDocuments() throws IOException {
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);
        InstallImpl installer = new InstallImpl(callback, this.tempDir.toString());
        Path verifier = Path.of(installer.getVerificationDirectory(), "old.sh_verifier.sh");
        Path metadata = verifier.getParent().getParent().resolve("old.sh_persistance");
        Files.writeString(verifier, "#!/bin/sh\nexit 42\n");
        Files.writeString(metadata, "publisherpid=publisher\npersistance.file.name=old.sh\n");

        installer.sendInstallConfirmations("publisher", mock(CloudNotificationPublisher.class));

        assertTrue(Files.isRegularFile(verifier));
        assertTrue(Files.isRegularFile(metadata));
        verifyNoInteractions(callback);
    }

    @Test
    public void testUnapprovedLegacyUpdateDoesNotWriteDispatchState() throws IOException {
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);
        InstallImpl installer = new InstallImpl(callback, this.tempDir.toString());
        Path script = Files.writeString(this.tempDir.resolve("old.sh"), "#!/bin/sh\nexit 42\n");
        var options = new DeploymentPackageInstallOptions("old", "1.0");
        options.setJobId(1234L);

        assertThrows(KuraException.class, () -> installer.installSh(options, script.toFile()));

        assertTrue(Files.isRegularFile(script));
        assertFalse(Files.exists(this.tempDir.resolve("persistance/old.sh_persistance")));
        verifyNoInteractions(callback);
    }

    @Test
    public void testSystemUpdateResultRequiresTheOriginalEndpointAndJob() throws IOException {
        var callback = mock(CloudDeploymentHandlerV2.class);
        var installer = new InstallImpl(callback, this.tempDir.toString());
        var script = Files.createFile(this.tempDir.resolve("update-1.0.sh")).toRealPath();
        Path verification = Path.of(installer.getVerificationDirectory());
        Path metadata = verification.getParent().resolve("update-1.0.sh_persistance");
        String publisher = "org.eclipse.kura.cloud.publisher.CloudNotificationPublisher";
        Files.writeString(metadata, "publisherpid=" + publisher + "\njob.id=1234\n"
                + "persistance.file.name=update-1.0.sh\ndp.version=1.0\nclient.id=gateway\n"
                + "requester.client.id=requester\nnotification.publisher.endpoint=cloud.orig\n");
        var options = new DeploymentPackageInstallOptions("update", "1.0");
        options.setJobId(1234L);
        options.setClientId("gateway");
        options.setRequestClientId("requester");
        options.setNotificationPublisherPid(publisher);
        var execution = mock(SystemUpdateExecution.class);
        var publication = mock(SystemUpdatePublication.class);
        when(publication.admitExecution(script, 1234L)).thenReturn(execution);
        when(execution.inspectResult()).thenReturn(Outcome.COMPLETED);

        try (var publications = mockStatic(SystemUpdatePublication.class)) {
            publications.when(() -> SystemUpdatePublication.openRecorded(verification, "update-1.0.sh"))
                    .thenReturn(publication);
            options.setNotificationPublisherEndpoint("cloud.other");
            assertEquals(Outcome.ABSENT, installer.inspectSystemUpdate(options, this.tempDir.toString()));
            options.setNotificationPublisherEndpoint("cloud.orig");
            options.setJobId(1235L);
            assertEquals(Outcome.ABSENT, installer.inspectSystemUpdate(options, this.tempDir.toString()));
            options.setJobId(1234L);
            options.setRequestClientId("other");
            assertEquals(Outcome.ABSENT, installer.inspectSystemUpdate(options, this.tempDir.toString()));
            verifyNoInteractions(execution);
            options.setRequestClientId("requester");
            assertEquals(Outcome.COMPLETED, installer.inspectSystemUpdate(options, this.tempDir.toString()));
            verify(execution).inspectResult();
            verify(execution, never()).runUpdate();
            verify(execution, never()).runVerifier();
            verifyNoInteractions(callback);
        }
    }

    @Test
    public void testOnlyTheRecordedKapuaEndpointCanVerifyAnUpdate() throws IOException {
        var callback = mock(CloudDeploymentHandlerV2.class);
        var installer = new InstallImpl(callback, this.tempDir.toString());
        Path verifier = Files.createFile(Path.of(installer.getVerificationDirectory(), "update.sh_verifier.sh"));
        Path metadata = verifier.getParent().getParent().resolve("update.sh_persistance");
        String pid = "org.eclipse.kura.cloud.publisher.CloudNotificationPublisher";
        String legacy = "publisherpid=" + pid + "\njob.id=1234\npersistance.file.name=update.sh\n"
                + "dp.name=update.sh\ndp.version=1.0\nclient.id=gateway\nrequester.client.id=requester\n";
        var execution = mock(SystemUpdateExecution.class);
        var publication = mock(SystemUpdatePublication.class);
        var publisher = mock(CloudNotificationPublisher.class);
        when(publication.admitVerification()).thenReturn(execution);
        when(execution.canVerify()).thenReturn(true);
        when(execution.jobId()).thenReturn(1234L);

        try (var publications = mockStatic(SystemUpdatePublication.class)) {
            publications.when(() -> SystemUpdatePublication.openVerifier(verifier)).thenReturn(publication);

            Files.writeString(metadata, legacy);
            installer.sendInstallConfirmations(pid, publisher);
            installer.sendInstallConfirmations(pid, "cloud.orig", publisher);
            verify(execution, never()).runVerifier();
            assertEquals(legacy, Files.readString(metadata));

            Files.writeString(metadata, legacy + "notification.publisher.endpoint=cloud.orig\n");
            installer.sendInstallConfirmations(pid, "cloud.other", publisher);
            verify(execution, never()).runVerifier();

            installer.sendInstallConfirmations(pid, "cloud.orig", publisher);
            verify(execution).runVerifier();
            verify(callback).publishMessage(argThat(options -> "cloud.orig".equals(
                    options.getNotificationPublisherEndpoint()) && options.getNotificationPublisher() == publisher),
                    any(), eq(InstallImpl.RESOURCE_INSTALL));
        }
    }

    @Test
    public void testRemovePackageFromConfFileNullDpaCPErrorMessage() {
        CloudDeploymentHandlerV2 callbackMock = mock(CloudDeploymentHandlerV2.class);
        String kuraDataDir = this.tempDir.toString();

        InstallImpl ii = new InstallImpl(callbackMock, kuraDataDir);
        assertThrows(java.io.UncheckedIOException.class, () -> ii.removePackageFromConfFile("test"));
    }

    @Test
    public void testRemovePackageFromConfFile() throws FileNotFoundException, IOException {
        CloudDeploymentHandlerV2 callbackMock = mock(CloudDeploymentHandlerV2.class);
        String kuraDataDir = this.tempDir.toString();

        InstallImpl ii = new InstallImpl(callbackMock, kuraDataDir);
        String dpaConfPath = this.tempDir.resolve("dpaconfig_test").toString();
        Files.writeString(Path.of(dpaConfPath), "test=testval\ntest2=testval2\n");
        ii.setDpaConfPath(dpaConfPath);

        ii.removePackageFromConfFile("test");

        File f = new File(dpaConfPath);
        assertTrue(f.exists(), "File is expected to be stored");

        Properties p = new Properties();
        try (FileReader reader = new FileReader(f)) {
            p.load(reader);
        }
        assertEquals(1, p.size());
        assertEquals("testval2", p.getProperty("test2"));
    }

    @Test
    void failedRegistryUpdateReportsUnknownAndSuppressesReboot() throws Exception {
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);
        InstallImpl installer = new InstallImpl(callback, this.tempDir.toString());
        Path registry = Files.writeString(this.tempDir.resolve("dpa.properties"), "existing=file:/existing.dp\n");
        Files.createLink(this.tempDir.resolve("linked.properties"), registry);
        installer.setDpaConfPath(registry.toString());
        installer.setPackagesPath(this.tempDir.toString());
        DeploymentPackage dp = mock(DeploymentPackage.class);
        when(dp.getName()).thenReturn("new");
        when(dp.getVersion()).thenReturn(new Version("1.0.0"));
        DeploymentAdmin admin = mock(DeploymentAdmin.class);
        when(admin.installDeploymentPackage(any())).thenReturn(dp);
        installer.setDeploymentAdmin(admin);
        DeploymentPackageInstallOptions options = new DeploymentPackageInstallOptions("new", "1.0.0");
        options.setJobId(48L);
        options.setClientId("registry-fixture");
        options.setReboot(true);
        doAnswer(call -> {
            KuraInstallPayload result = call.getArgument(1);
            assertEquals(InstallStatus.UNKNOWN.getStatusString(), result.getInstallStatus());
            return null;
        }).when(callback).publishMessage(eq(options), any(), eq(InstallImpl.RESOURCE_INSTALL));

        installer.installDp(options, Files.writeString(this.tempDir.resolve("new.dp"), "archive").toFile());
        verify(callback).publishMessage(eq(options), any(), eq(InstallImpl.RESOURCE_INSTALL));
        Mockito.verifyNoMoreInteractions(callback);
        assertEquals("existing=file:/existing.dp\n", Files.readString(registry));
        assertEquals("archive", Files.readString(this.tempDir.resolve("new_1.0.0.dp")));
        assertEquals("archive", Files.readString(this.tempDir.resolve("new.dp")));
    }

}
