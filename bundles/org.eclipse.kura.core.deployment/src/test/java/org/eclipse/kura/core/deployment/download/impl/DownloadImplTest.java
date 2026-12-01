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
 ******************************************************************************/
package org.eclipse.kura.core.deployment.download.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CancellationException;

import org.eclipse.kura.KuraException;
import org.eclipse.kura.core.deployment.CloudDeploymentHandlerV2;
import org.eclipse.kura.core.deployment.DownloadStatus;
import org.eclipse.kura.core.deployment.download.DeploymentPackageDownloadOptions;
import org.eclipse.kura.core.deployment.download.DownloadCountingOutputStream;
import org.eclipse.kura.core.deployment.download.DownloadFileUtilities;
import org.eclipse.kura.core.deployment.download.DownloadOptions;
import org.eclipse.kura.core.deployment.progress.ProgressEvent;
import org.eclipse.kura.core.testutil.TestUtil;
import org.eclipse.kura.deployment.hook.DeploymentHook;
import org.eclipse.kura.message.KuraResponsePayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.assertThrows;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

public class DownloadImplTest {

    @TempDir
    Path tempDir;

    @Test
    void preservesPublishedArtifactAndSuppressesHookOnChecksumRejection() throws Exception {
        Path published = Files.writeString(this.tempDir.resolve("name_version.dp"), "accepted before");
        DeploymentPackageDownloadOptions options = stagingOptions();
        options.setHash(checksum("expected"));
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);
        DownloadImpl download = stagedDownload(options, callback, "unexpected", "");

        download.downloadDeploymentPackageInternal();

        assertEquals("accepted before", Files.readString(published));
        verify(options.getDeploymentHook(), times(0)).postDownload(any(), any());
        verify(callback, times(0)).installDownloadedFile(any(), any());
        verify(callback).publishMessage(any(), any(), any());
        try (var entries = Files.list(this.tempDir)) {
            assertEquals(1, entries.count());
        }
    }

    @Test
    void publishesVerifiedArtifactBeforeCallingTheHook() throws Exception {
        Path published = Files.writeString(this.tempDir.resolve("name_version.dp"), "accepted before");
        DeploymentPackageDownloadOptions options = stagingOptions();
        options.setHash(checksum("accepted now"));
        doAnswer(call -> {
            assertEquals("accepted now", Files.readString(published));
            return null;
        }).when(options.getDeploymentHook()).postDownload(any(), any());
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);
        stagedDownload(options, callback, "accepted now", "").downloadDeploymentPackageInternal();
        verify(options.getDeploymentHook()).postDownload(any(), any());
        verify(callback).publishMessage(any(), any(), any());
    }

    @Test
    void failedVerifierDoesNotDisplaceEitherExistingArtifact() throws Exception {
        Path primary = Files.writeString(this.tempDir.resolve("name-version.sh"), "previous update");
        Path verifier = Files.writeString(this.tempDir.resolve("name-version.sh_verifier.sh"), "previous verifier");
        DeploymentPackageDownloadOptions options = stagingOptions();
        options.setSystemUpdate(true);
        options.setVerifierURI("verifier");
        options.setHash(checksum("accepted content"));
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);
        DownloadImpl download = stagedDownload(options, callback, "accepted content", "rejected content");
        download.setVerificationDirectory(this.tempDir.toString());

        download.downloadDeploymentPackageInternal();

        assertEquals("previous update", Files.readString(primary));
        assertEquals("previous verifier", Files.readString(verifier));
        verify(options.getDeploymentHook(), times(0)).postDownload(any(), any());
        try (var entries = Files.list(this.tempDir)) {
            assertEquals(2, entries.filter(path -> !path.getFileName().toString().endsWith(".lock")).count());
        }
    }

    @Test
    void primaryAndVerifierRejectOutOfDirectoryNamesAndSymbolicLinkLeaves() throws Exception {
        DeploymentPackageDownloadOptions options = stagingOptions();
        options.setDpVersion("../outside");
        assertThrows(IOException.class, () -> DownloadFileUtilities.getDpDownloadFile(options));
        assertThrows(IOException.class, () -> DownloadFileUtilities.getVerifierFile(options, this.tempDir.toString()));
        options.setDpVersion("version");
        Path original = Files.writeString(this.tempDir.resolve("original"), "keep");
        Files.createSymbolicLink(this.tempDir.resolve("name_version.dp"), original.getFileName());
        assertThrows(IOException.class, () -> DownloadFileUtilities.deleteDownloadedFile(options));
        assertEquals("keep", Files.readString(original));
    }

    private DeploymentPackageDownloadOptions stagingOptions() {
        DeploymentPackageDownloadOptions options = new DeploymentPackageDownloadOptions("package", "name", "version");
        options.setDownloadDirectory(this.tempDir.toString());
        options.setDownloadForced(true);
        options.setInstall(false);
        options.setJobId(1234L);
        options.setDeploymentHook(mock(DeploymentHook.class));
        options.setHookProperties(Map.of());
        return options;
    }

    private static DownloadImpl stagedDownload(DeploymentPackageDownloadOptions options,
            CloudDeploymentHandlerV2 callback, String primary, String verifier) {
        return new DownloadImpl(options, callback) {
            @Override
            protected DownloadCountingOutputStream getDownloadInstance(String protocol, DownloadOptions request) {
                DownloadCountingOutputStream transport = mock(DownloadCountingOutputStream.class);
                byte[] payload = ("verifier".equals(request.getDownloadURL()) ? verifier : primary)
                        .getBytes(StandardCharsets.UTF_8);
                try {
                    doAnswer(call -> {
                        request.getOut().write(payload);
                        progressChanged(new ProgressEvent(this, options, payload.length, 100,
                                DownloadStatus.COMPLETED.getStatusString(), request.getAlreadyDownloaded()));
                        return null;
                    }).when(transport).startWork();
                } catch (KuraException e) {
                    throw new IllegalStateException(e);
                }
                return transport;
            }
        };
    }

    private static String checksum(String text) throws Exception {
        byte[] sha = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        return "SHA-256:" + HexFormat.of().formatHex(sha);
    }

    @Test
    public void testProgressChanged() {
        String deployUri = "uri";
        String dpName = "name";
        String dpVersion = "version";
        long jobId = 1234L;

        DeploymentPackageDownloadOptions options = new DeploymentPackageDownloadOptions(deployUri, dpName, dpVersion);
        options.setJobId(jobId);
        options.setDownloadDirectory(this.tempDir.toString());
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);

        DownloadImpl di = new DownloadImpl(options, callback);

        Object source = "src";
        int transferSize = 1234;
        int transferProgress = 75;
        String transferStatus = DownloadStatus.IN_PROGRESS.getStatusString();
        int downloadIndex = 1;
        String exceptionMessage = "test";
        ProgressEvent progressEvent = new ProgressEvent(source, options, transferSize, transferProgress, transferStatus,
                downloadIndex);
        progressEvent.setExceptionMessage(exceptionMessage);

        doAnswer(new Answer<Object>() {

            @Override
            public Object answer(InvocationOnMock invocation) throws Throwable {
                Object[] args = invocation.getArguments();
                assertEquals(3, args.length);

                assertEquals(options, args[0]);
                assertEquals(DownloadImpl.RESOURCE_DOWNLOAD, args[2]);

                assertNotNull(args[1]);

                KuraNotifyPayload knp = (KuraNotifyPayload) args[1];

                assertNotNull(knp.getTimestamp());
                assertEquals(transferSize, knp.getTransferSize());
                assertEquals(transferProgress, knp.getTransferProgress());
                assertEquals(transferStatus, knp.getTransferStatus());
                assertEquals(jobId, (long) knp.getJobId());
                assertNotNull(knp.getErrorMessage());
                assertEquals(exceptionMessage, knp.getErrorMessage());
                assertEquals(downloadIndex, (int) knp.getMissingDownloads());

                return null;
            }
        }).when(callback).publishMessage(any(), any(), any());

        di.progressChanged(progressEvent);

        verify(callback).publishMessage(any(), any(), any());
    }

    @Test
    public void testDownloadDeploymentPackageInternalCancel() throws KuraException, NoSuchFieldException {
        String deployUri = "uri";
        String dpName = "name";
        String dpVersion = "version";
        long jobId = 1234L;

        DeploymentPackageDownloadOptions options = new DeploymentPackageDownloadOptions(deployUri, dpName, dpVersion);
        options.setJobId(jobId);
        options.setDownloadDirectory(this.tempDir.toString());

        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);

        DownloadImpl di = new DownloadImpl(options, callback) {

            @Override
            protected DownloadCountingOutputStream getDownloadInstance(String protocol,
                    DownloadOptions downloadOptions) {
                throw new CancellationException("test");
            }
        };

        di.downloadDeploymentPackageInternal();

        verify(callback, times(0)).publishMessage(any(), any(), any());
        verify(callback, times(0)).installDownloadedFile(any(), any());
    }

    @Test
    public void testDownloadDeploymentPackageInternalFail() throws KuraException {
        String deployUri = "uri";
        String dpName = "name";
        String dpVersion = "version";
        long jobId = 1234L;

        DeploymentPackageDownloadOptions options = new DeploymentPackageDownloadOptions(deployUri, dpName, dpVersion);
        options.setJobId(jobId);
        options.setDownloadDirectory(this.tempDir.toString());
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);

        DownloadImpl di = new DownloadImpl(options, callback) {

            @Override
            protected DownloadCountingOutputStream getDownloadInstance(String protocol,
                    DownloadOptions downloadOptions) {
                var progress = new ProgressEvent(this, options, 12, 50,
                        DownloadStatus.FAILED.getStatusString(), downloadOptions.getAlreadyDownloaded());
                progress.setExceptionMessage("transport diagnostic");
                progressChanged(progress);
                throw new RuntimeException("test");
            }
        };

        doAnswer(new Answer<Void>() {

            @Override
            public Void answer(InvocationOnMock invocation) throws Throwable {
                Object[] args = invocation.getArguments();
                assertEquals(3, args.length);

                assertEquals(options, args[0]);
                assertEquals(DownloadImpl.RESOURCE_DOWNLOAD, args[2]);

                assertNotNull(args[1]);

                KuraNotifyPayload knp = (KuraNotifyPayload) args[1];

                assertNotNull(knp.getTimestamp());
                assertEquals(0, knp.getTransferSize());
                assertEquals(0, knp.getTransferProgress());
                assertEquals(DownloadStatus.FAILED.getStatusString(), knp.getTransferStatus());
                assertEquals(jobId, (long) knp.getJobId());
                assertNotNull(knp.getErrorMessage());
                assertEquals("Error during download process and verification!", knp.getErrorMessage());
                assertEquals(0, (int) knp.getMissingDownloads());

                return null;
            }
        }).when(callback).publishMessage(any(), any(), any());

        di.downloadDeploymentPackageInternal();

        verify(callback).publishMessage(any(), any(), any());
        verify(callback, times(0)).installDownloadedFile(any(), any());
    }

    @Test
    public void testDownloadInProgressSyncMessage() {
        long jobId = 1234L;

        KuraResponsePayload respPayload = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
        DownloadCountingOutputStream downloadHelper = mock(DownloadCountingOutputStream.class);
        DeploymentPackageDownloadOptions downloadOptions = new DeploymentPackageDownloadOptions("", "", "");
        downloadOptions.setJobId(jobId);

        Long size = 1230L;
        Long progress = 75L;
        DownloadStatus statuss = DownloadStatus.IN_PROGRESS;
        when(downloadHelper.getTotalBytes()).thenReturn(size);
        when(downloadHelper.getDownloadTransferProgressPercentage()).thenReturn(progress);
        when(downloadHelper.getDownloadTransferStatus()).thenReturn(statuss);

        DownloadImpl.downloadInProgressSyncMessage(respPayload, downloadHelper, downloadOptions);

        assertNotNull(respPayload.getTimestamp());
        assertEquals(size.intValue(), respPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_SIZE));
        assertEquals(progress.intValue(), respPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_PROGRESS));
        assertEquals(statuss.getStatusString(), respPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_STATUS));
        assertEquals(jobId, respPayload.getMetric(KuraNotifyPayload.METRIC_JOB_ID));
    }

    @Test
    public void testDownloadAlreadyDoneSyncMessage() {
        KuraResponsePayload respPayload = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);

        DownloadImpl.downloadAlreadyDoneSyncMessage(respPayload);

        assertNotNull(respPayload.getTimestamp());
        assertEquals(0, respPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_SIZE));
        assertEquals(100, respPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_PROGRESS));
        assertEquals(DownloadStatus.ALREADY_DONE.getStatusString(),
                respPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_STATUS));
        assertNull(respPayload.getMetric(KuraNotifyPayload.METRIC_JOB_ID));
    }

    @Test
    void rejectsUnsupportedTransportWithoutPublishingAFile() throws Exception {
        DeploymentPackageDownloadOptions options = stagingOptions();
        options.setDownloadProtocol("ftp");
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);
        new DownloadImpl(options, callback).downloadDeploymentPackageInternal();

        assertFalse(Files.exists(this.tempDir.resolve("name_version.dp")));
        verify(options.getDeploymentHook(), times(0)).postDownload(any(), any());
        verify(callback).publishMessage(any(), any(), any());
    }

    @Test
    void rejectsMalformedChecksumWithoutPublishingAFile() throws Exception {
        assertRejectedChecksum("hash");
    }

    @Test
    void rejectsIncorrectChecksumWithoutPublishingAFile() throws Exception {
        assertRejectedChecksum("MD5:hash");
    }

    private void assertRejectedChecksum(String checksum) throws Exception {
        DeploymentPackageDownloadOptions options = stagingOptions();
        options.setHash(checksum);
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);
        stagedDownload(options, callback, "", "").downloadDeploymentPackageInternal();

        assertFalse(Files.exists(this.tempDir.resolve("name_version.dp")));
        verify(options.getDeploymentHook(), times(0)).postDownload(any(), any());
        verify(callback).publishMessage(any(), any(), any());
        verify(callback, times(0)).installDownloadedFile(any(), any());
    }

    @Test
    void supportsAnExistingChecksumAlgorithmAndEmptyArtifact() throws Exception {
        DeploymentPackageDownloadOptions options = stagingOptions();
        options.setHash("MD5:d41d8cd98f00b204e9800998ecf8427e");
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);
        stagedDownload(options, callback, "", "").downloadDeploymentPackageInternal();

        assertEquals(0, Files.size(this.tempDir.resolve("name_version.dp")));
        verify(options.getDeploymentHook()).postDownload(any(), any());
    }

    @Test
    void pendingStatusWaitsForPublicationAfterTransportCompletes() {
        var options = stagingOptions();
        var response = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
        DownloadImpl.downloadInProgressSyncMessage(response, null, options);
        assertEquals(0, response.getMetric(KuraNotifyPayload.METRIC_TRANSFER_PROGRESS));
        assertEquals(DownloadStatus.IN_PROGRESS.getStatusString(),
                response.getMetric(KuraNotifyPayload.METRIC_TRANSFER_STATUS));

        DownloadCountingOutputStream transport = mock(DownloadCountingOutputStream.class);
        when(transport.getDownloadTransferStatus()).thenReturn(DownloadStatus.COMPLETED);
        when(transport.getDownloadTransferProgressPercentage()).thenReturn(100L);
        DownloadImpl.downloadInProgressSyncMessage(response, transport, options);
        assertEquals(100, response.getMetric(KuraNotifyPayload.METRIC_TRANSFER_PROGRESS));
        assertEquals(DownloadStatus.IN_PROGRESS.getStatusString(),
                response.getMetric(KuraNotifyPayload.METRIC_TRANSFER_STATUS));
    }

    @Test
    public void testAlreadyDownloadedAsync() throws Throwable {
        String deployUri = "uri";
        String dpName = "name";
        String dpVersion = "version";
        long jobId = 1234L;

        DeploymentPackageDownloadOptions options = new DeploymentPackageDownloadOptions(deployUri, dpName, dpVersion);
        options.setJobId(jobId);
        options.setDownloadDirectory(this.tempDir.toString());
        CloudDeploymentHandlerV2 callback = mock(CloudDeploymentHandlerV2.class);

        DownloadImpl di = new DownloadImpl(options, callback);

        doAnswer(new Answer<Void>() {

            @Override
            public Void answer(InvocationOnMock invocation) throws Throwable {
                Object[] args = invocation.getArguments();
                assertEquals(3, args.length);

                assertEquals(options, args[0]);
                assertEquals(DownloadImpl.RESOURCE_DOWNLOAD, args[2]);

                assertNotNull(args[1]);

                KuraNotifyPayload knp = (KuraNotifyPayload) args[1];

                assertNotNull(knp.getTimestamp());
                assertEquals(0, knp.getTransferSize());
                assertEquals(100, knp.getTransferProgress());
                assertEquals(DownloadStatus.COMPLETED.getStatusString(), knp.getTransferStatus());
                assertEquals(jobId, (long) knp.getJobId());
                assertNull(knp.getErrorMessage());

                return null;
            }
        }).when(callback).publishMessage(any(), any(), any());

        TestUtil.invokePrivate(di, "alreadyDownloadedAsync");

        verify(callback).publishMessage(any(), any(), any());
        verify(callback, times(0)).installDownloadedFile(any(), any());
    }

}
