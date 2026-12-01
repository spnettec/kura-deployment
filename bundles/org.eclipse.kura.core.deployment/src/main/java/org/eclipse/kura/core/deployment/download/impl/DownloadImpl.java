/*******************************************************************************
 * Copyright (c) 2011, 2020 Eurotech and/or its affiliates and others
 * 
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 * 
 * SPDX-License-Identifier: EPL-2.0
 * 
 * Contributors:
 *  Eurotech
 *******************************************************************************/
package org.eclipse.kura.core.deployment.download.impl;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CancellationException;

import org.eclipse.kura.KuraErrorCode;
import org.eclipse.kura.KuraException;
import org.eclipse.kura.core.deployment.CloudDeploymentHandlerV2;
import org.eclipse.kura.core.deployment.DownloadStatus;
import org.eclipse.kura.core.deployment.download.DeploymentPackageDownloadOptions;
import org.eclipse.kura.core.deployment.download.DownloadCountingOutputStream;
import org.eclipse.kura.core.deployment.download.DownloadFactory;
import org.eclipse.kura.core.deployment.download.DownloadFileUtilities;
import org.eclipse.kura.core.deployment.download.DownloadOptions;
import org.eclipse.kura.core.deployment.download.SystemUpdatePublication;
import org.eclipse.kura.core.deployment.hook.DeploymentHookOutcomeUncertainException;
import org.eclipse.kura.core.deployment.progress.ProgressEvent;
import org.eclipse.kura.core.deployment.progress.ProgressListener;
import org.eclipse.kura.core.deployment.util.HashUtil;
import org.eclipse.kura.deployment.hook.DeploymentHook;
import org.eclipse.kura.message.KuraResponsePayload;
import org.eclipse.kura.ssl.SslManagerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DownloadImpl implements ProgressListener {

    private static final Logger s_logger = LoggerFactory.getLogger(DownloadImpl.class);
    public static final String RESOURCE_DOWNLOAD = "download";

    private final CloudDeploymentHandlerV2 callback;
    private final DeploymentPackageDownloadOptions options;
    private final List<ProgressEvent> completedTransfers = new ArrayList<>();
    private ProgressEvent failedTransfer;
    private volatile DownloadCountingOutputStream downloadHelper;
    private SslManagerService sslManagerService;
    private boolean alreadyDownloadedFlag;
    private String verificationDirectory;
    private long maxDownloadSizeBytes = CloudDeploymentHandlerV2.MAX_DOWNLOAD_SIZE_DEFAULT;

    public DownloadImpl(DeploymentPackageDownloadOptions options, CloudDeploymentHandlerV2 callback) {
        this.options = options;
        this.callback = callback;
    }

    // ----------------------------------------------------------------
    //
    // Public methods
    //
    // ----------------------------------------------------------------

    public DownloadCountingOutputStream getDownloadHelper() {
        return this.downloadHelper;
    }

    public void setSslManager(SslManagerService sslManager) {
        this.sslManagerService = sslManager;
    }

    public void setAlreadyDownloadedFlag(boolean alreadyDownloaded) {
        this.alreadyDownloadedFlag = alreadyDownloaded;
    }

    public void setVerificationDirectory(String verificationDirectory) {
        this.verificationDirectory = verificationDirectory;
    }

    public void setMaxDownloadSizeBytes(long maxDownloadSizeBytes) {
        this.maxDownloadSizeBytes = maxDownloadSizeBytes;
    }

    @Override
    public void progressChanged(ProgressEvent progress) {
        String status = progress.getTransferStatus();
        if (DownloadStatus.COMPLETED.getStatusString().equals(status)) {
            // The transport finished, but the artifact is not yet verified and published.
            this.completedTransfers.add(progress);
        } else if (DownloadStatus.FAILED.getStatusString().equals(status)) {
            // Keep the transport diagnosis for the job's terminal notification.
            this.failedTransfer = progress;
        } else {
            publishProgress(progress);
        }
    }

    private void publishProgress(ProgressEvent progress) {
        s_logger.info("{}% downloaded", progress.getTransferProgress());

        KuraNotifyPayload notify = new KuraNotifyPayload(progress.getClientId());
        notify.setTimestamp(new Date());
        notify.setTransferSize(progress.getTransferSize());
        notify.setTransferProgress(progress.getTransferProgress());
        notify.setTransferStatus(progress.getTransferStatus());
        notify.setJobId(progress.getJobId());
        if (progress.getExceptionMessage() != null) {
            notify.setErrorMessage(progress.getExceptionMessage());
        }

        notify.setTransferIndex(progress.getDownloadIndex());

        this.callback.publishMessage(this.options, notify, RESOURCE_DOWNLOAD);
    }

    public void downloadDeploymentPackageInternal() throws KuraException {
        File dpFile;
        int downloadIndex = 0;
        boolean useExisting = this.alreadyDownloadedFlag && !this.options.isDownloadForced();
        this.completedTransfers.clear();
        this.failedTransfer = null;
        try {
            dpFile = DownloadFileUtilities.getDpDownloadFile(this.options);
            try (SystemUpdatePublication publication = openPublication(dpFile)) {
                if (useExisting) {
                    if (publication != null) {
                        publication.requirePublished(dpFile.toPath());
                    }
                    if (!DownloadFileUtilities.existsAsRegularFile(dpFile.toPath())) {
                        throw new IOException("The downloaded artifact is unavailable");
                    }
                    verifyChecksum(dpFile);
                } else {
                    boolean pair = publication != null && this.options.getVerifierURL() != null;
                    if (publication != null) {
                        publication.requireNewDownload(dpFile.toPath(), this.options.getJobId());
                        if (!pair) {
                            publication.requireUnpaired(dpFile.toPath());
                        }
                    }
                    try (StagedDownload artifact = stageDownload(dpFile.toPath(), this.options.getDeployUri(),
                            downloadIndex)) {
                        downloadIndex++;
                        if (this.options.getVerifierURL() != null) {
                            Path verifierPath = DownloadFileUtilities.getVerifierFile(this.options,
                                    this.verificationDirectory);
                            try (StagedDownload verifier = stageDownload(verifierPath, this.options.getVerifierURL(),
                                    downloadIndex)) {
                                if (pair) {
                                    publication.publish(artifact.target(), artifact.temporary(), verifier.target(),
                                            verifier.temporary(), this.options.getJobId());
                                } else {
                                    verifier.publish();
                                }
                            }
                        }
                        if (!pair && publication != null) {
                            publication.publish(artifact.target(), artifact.temporary(), null, null,
                                    this.options.getJobId());
                        } else if (!pair) {
                            artifact.publish();
                        }
                    }
                }
            }
        } catch (CancellationException e) {
            s_logger.debug("Download cancelled", e);
            return;
        } catch (Exception e) {
            s_logger.info("Download exception", e);
            if (this.failedTransfer != null) {
                publishProgress(this.failedTransfer);
            } else {
                downloadFailedAsync(downloadIndex, null);
            }
            return;
        }

        try {
            final DeploymentHook hook = this.options.getDeploymentHook();
            if (hook != null) {
                hook.postDownload(this.options.getHookRequestContext(), this.options.getHookProperties());
            }
        } catch (Exception e) {
            s_logger.warn("DeploymentHook cancelled operation at postDownload phase");
            downloadFailedAsync(downloadIndex, e);
            throw e;
        }

        if (useExisting) {
            alreadyDownloadedAsync();
        } else {
            this.completedTransfers.forEach(this::publishProgress);
        }
        this.completedTransfers.clear();

        if (this.options.isInstall()) {
            s_logger.info("Ready to install");
            this.callback.installDownloadedFile(dpFile, this.options);
        }
    }

    private SystemUpdatePublication openPublication(File file) throws IOException {
        if (!this.options.getSystemUpdate()) {
            return null;
        }
        if (this.verificationDirectory == null) {
            throw new IOException("SystemUpdate verification directory is unavailable");
        }
        return SystemUpdatePublication.open(Path.of(this.verificationDirectory), file.getName());
    }

    public boolean isAlreadyDownloaded() throws KuraException {
        try {
            File dp = DownloadFileUtilities.getDpDownloadFile(this.options);
            try (SystemUpdatePublication publication = openPublication(dp)) {
                return publication == null ? DownloadFileUtilities.existsAsRegularFile(dp.toPath())
                        : publication.isAvailable(dp.toPath());
            }
        } catch (Exception e) {
            throw new KuraException(KuraErrorCode.INTERNAL_ERROR, e);
        }
    }

    public boolean deleteDownloadedFile() throws KuraException {
        try {
            File dp = DownloadFileUtilities.getDpDownloadFile(this.options);
            try (SystemUpdatePublication publication = openPublication(dp)) {
                if (publication != null) {
                    return publication.retire(dp.toPath());
                }
                return DownloadFileUtilities.deleteDownloadedFile(this.options);
            }
        } catch (Exception e) {
            throw new KuraException(KuraErrorCode.INTERNAL_ERROR, e);
        }
    }

    protected DownloadCountingOutputStream getDownloadInstance(String protocol, DownloadOptions downloadOptions) {
        return DownloadFactory.getDownloadInstance(protocol, downloadOptions);
    }

    // ----------------------------------------------------------------
    //
    // Private methods
    //
    // ----------------------------------------------------------------

    private StagedDownload stageDownload(Path target, String url, int downloadIndex) throws Exception {
        Path temporary = Files.createTempFile(target.getParent(), ".kura-download-", ".partial");
        StagedDownload staged = new StagedDownload(temporary, target);
        try {
            try (OutputStream output = Files.newOutputStream(temporary, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                DownloadOptions downloadOptions = new DownloadOptions();
                downloadOptions.setOut(output);
                downloadOptions.setRequestOptions(this.options);
                downloadOptions.setCallback(this);
                downloadOptions.setSslManagerService(this.sslManagerService);
                downloadOptions.setDownloadURL(url);
                downloadOptions.setAlreadyDownloaded(downloadIndex);
                downloadOptions.setMaxDownloadSizeBytes(this.maxDownloadSizeBytes);

                this.downloadHelper = getDownloadInstance(this.options.getDownloadProtocol(), downloadOptions);
                if (this.downloadHelper == null) {
                    throw new IOException("Unsupported deployment transfer protocol");
                }
                this.downloadHelper.startWork();
                this.downloadHelper.close();
            }
            verifyChecksum(temporary.toFile());
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            }
            return staged;
        } catch (Exception e) {
            try {
                staged.close();
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    private void verifyChecksum(File file) throws Exception {
        String expected = this.options.getHash();
        if (expected == null) {
            return;
        }
        String[] parts = expected.split(":", 2);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            throw new KuraException(KuraErrorCode.INVALID_PARAMETER, "Invalid deployment checksum");
        }
        String algorithm = parts[0].trim();
        String checksum = HashUtil.hash(algorithm, file);
        if (!parts[1].trim().equals(checksum)) {
            throw new KuraException(KuraErrorCode.INVALID_PARAMETER, "Deployment checksum verification failed");
        }
    }

    private record StagedDownload(Path temporary, Path target) implements AutoCloseable {

        private void publish() throws IOException {
            DownloadFileUtilities.existsAsRegularFile(this.target);
            Files.move(this.temporary, this.target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        @Override
        public void close() throws IOException {
            Files.deleteIfExists(this.temporary);
        }
    }

    // Synchronous messages
    public static void downloadInProgressSyncMessage(KuraResponsePayload respPayload,
            DownloadCountingOutputStream downloadHelper, DeploymentPackageDownloadOptions downloadOptions) {
        respPayload.setTimestamp(new Date());
        int size = 0;
        int progress = 0;
        DownloadStatus status = DownloadStatus.IN_PROGRESS;
        if (downloadHelper != null) {
            size = downloadHelper.getTotalBytes().intValue();
            progress = downloadHelper.getDownloadTransferProgressPercentage().intValue();
            DownloadStatus transport = downloadHelper.getDownloadTransferStatus();
            if (transport != DownloadStatus.COMPLETED) {
                status = transport;
            }
        }
        respPayload.addMetric(KuraNotifyPayload.METRIC_TRANSFER_SIZE, size);
        respPayload.addMetric(KuraNotifyPayload.METRIC_TRANSFER_PROGRESS, progress);
        respPayload.addMetric(KuraNotifyPayload.METRIC_TRANSFER_STATUS, status.getStatusString());
        respPayload.addMetric(KuraNotifyPayload.METRIC_JOB_ID, downloadOptions.getJobId());
    }

    public static void downloadAlreadyDoneSyncMessage(KuraResponsePayload respPayload) {
        respPayload.setTimestamp(new Date());
        respPayload.addMetric(KuraNotifyPayload.METRIC_TRANSFER_SIZE, 0);
        respPayload.addMetric(KuraNotifyPayload.METRIC_TRANSFER_PROGRESS, 100);
        respPayload.addMetric(KuraNotifyPayload.METRIC_TRANSFER_STATUS, DownloadStatus.ALREADY_DONE.getStatusString());
    }

    private void alreadyDownloadedAsync() {
        KuraNotifyPayload notify = new KuraNotifyPayload(this.options.getClientId());
        notify.setTimestamp(new Date());
        notify.setTransferSize(0);
        notify.setTransferProgress(100);
        notify.setTransferStatus(DownloadStatus.COMPLETED.getStatusString());
        notify.setJobId(this.options.getJobId());

        this.callback.publishMessage(this.options, notify, RESOURCE_DOWNLOAD);
    }

    private void downloadFailedAsync(int downloadIndex, Exception e) {
        KuraNotifyPayload notify = new KuraNotifyPayload(this.options.getClientId());
        notify.setTimestamp(new Date());
        notify.setTransferSize(0);
        notify.setTransferProgress(0);
        DownloadStatus status = e instanceof DeploymentHookOutcomeUncertainException ? DownloadStatus.UNKNOWN
                : DownloadStatus.FAILED;
        notify.setTransferStatus(status.getStatusString());
        notify.setJobId(this.options.getJobId());
        notify.setErrorMessage(e == null ? "Error during download process and verification!" : e.getMessage()); // message
                                                                                                                // to
                                                                                                                // get
                                                                                                                // cause
        notify.setTransferIndex(downloadIndex);

        this.callback.publishMessage(this.options, notify, RESOURCE_DOWNLOAD);
    }

}
