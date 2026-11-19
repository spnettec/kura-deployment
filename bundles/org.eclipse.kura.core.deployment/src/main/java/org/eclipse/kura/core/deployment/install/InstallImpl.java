/*******************************************************************************
 * Copyright (c) 2011, 2022 Eurotech and/or its affiliates and others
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
 *******************************************************************************/
package org.eclipse.kura.core.deployment.install;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Date;
import java.util.Properties;

import org.apache.commons.io.FileUtils;
import org.eclipse.kura.KuraErrorCode;
import org.eclipse.kura.KuraException;
import org.eclipse.kura.KuraProcessExecutionErrorException;
import org.eclipse.kura.cloudconnection.publisher.CloudNotificationPublisher;
import org.eclipse.kura.core.deployment.CloudDeploymentHandlerV2;
import org.eclipse.kura.core.deployment.DeploymentPackageOptions;
import org.eclipse.kura.core.deployment.InstallStatus;
import org.eclipse.kura.core.deployment.download.DeploymentPackageDownloadOptions;
import org.eclipse.kura.core.deployment.download.DownloadFileUtilities;
import org.eclipse.kura.core.deployment.download.SystemUpdateExecution;
import org.eclipse.kura.core.deployment.download.SystemUpdatePublication;
import org.eclipse.kura.core.deployment.util.FileUtilities;
import org.eclipse.kura.message.KuraResponsePayload;
import org.osgi.service.deploymentadmin.DeploymentAdmin;
import org.osgi.service.deploymentadmin.DeploymentException;
import org.osgi.service.deploymentadmin.DeploymentPackage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class InstallImpl {

    private static final Logger logger = LoggerFactory.getLogger(InstallImpl.class);

    private static final int PROGRESS_COMPLETE = 100;
    private static final String MESSAGE_CONFIGURATION_FILE_NOT_SPECIFIED = "Configuration file not specified";

    public static final String RESOURCE_INSTALL = "install";

    public static final String PERSISTANCE_SUFFIX = "_persistance";
    public static final String PERSISTANCE_FOLDER_NAME = "persistance";
    public static final String PERSISTANCE_VERIFICATION_FOLDER_NAME = "verification";
    public static final String PERSISTANCE_FILE_NAME = "persistance.file.name";

    private DeploymentPackageInstallOptions options;
    private final CloudDeploymentHandlerV2 callback;
    private DeploymentAdmin deploymentAdmin;
    private String dpaConfPath;
    private final String installVerifDir;
    private final String installPersistanceDir;
    private String packagesPath;

    public InstallImpl(CloudDeploymentHandlerV2 callback, String kuraDataDir) {
        this.callback = callback;

        StringBuilder pathSB = new StringBuilder();
        pathSB.append(kuraDataDir);
        pathSB.append(File.separator);
        pathSB.append(PERSISTANCE_FOLDER_NAME);
        this.installPersistanceDir = pathSB.toString();
        File installPersistanceDirFile = new File(this.installPersistanceDir);
        if (!installPersistanceDirFile.exists()) {
            installPersistanceDirFile.mkdir();
        }

        pathSB = new StringBuilder();
        pathSB.append(this.installPersistanceDir);
        pathSB.append(File.separator);
        pathSB.append(PERSISTANCE_VERIFICATION_FOLDER_NAME);
        this.installVerifDir = pathSB.toString();
        File installVerificationDir = new File(this.installVerifDir);
        if (!installVerificationDir.exists()) {
            installVerificationDir.mkdir();
        }
    }

    public String getVerificationDirectory() {
        return this.installVerifDir;
    }

    public Properties getDeployedPackages() {
        Properties deployedPackages = new Properties();
        try (FileInputStream fis = new FileInputStream(this.dpaConfPath);) {
            deployedPackages.load(fis);
        } catch (IOException e) {
            logger.error("Error opening package configuration file", e);
        }
        return deployedPackages;
    }

    public void setOptions(DeploymentPackageInstallOptions options) {
        this.options = options;
    }

    public void setPackagesPath(String packagesPath) {
        this.packagesPath = packagesPath;
    }

    public void setDeploymentAdmin(DeploymentAdmin deploymentAdmin) {
        this.deploymentAdmin = deploymentAdmin;
    }

    public void setDpaConfPath(String dpaConfPath) {
        this.dpaConfPath = dpaConfPath;
    }

    public void installDp(DeploymentPackageInstallOptions options, File dpFile) {
        try {
            installDeploymentPackageInternal(dpFile);
            installCompleteAsync(options, dpFile.getName());
            logger.info("Install completed!");
        } catch (Exception e) {
            logger.info("Install failed!");
            installFailedAsync(options, dpFile.getName(), e);
            return;
        }
        if (options.isReboot()) {
            this.callback.rebootAfterDeployment(options.getRebootDelay());
        }
    }

    public void checkSystemUpdatePublication(File script, long job) throws IOException {
        Path path = systemUpdatePath(script);
        try (SystemUpdatePublication publication = openPublication(path)) {
            publication.admitExecution(path, job).requireUnclaimedUpdate();
        }
    }

    private SystemUpdatePublication openPublication(Path path) throws IOException {
        return SystemUpdatePublication.open(Path.of(this.installVerifDir), path.getFileName().toString());
    }

    private static Path systemUpdatePath(File script) throws IOException {
        Path original = script.toPath().toAbsolutePath();
        Path path = original.getParent().toRealPath().resolve(original.getFileName());
        if (!DownloadFileUtilities.existsAsRegularFile(path)) {
            throw new IOException("The SystemUpdate script is unavailable");
        }
        return path;
    }

    public void installSh(DeploymentPackageOptions options, File shFile) throws KuraException {
        boolean withoutVerifier;
        try {
            Path path = systemUpdatePath(shFile);
            try (SystemUpdatePublication publication = openPublication(path)) {
                SystemUpdateExecution execution = publication.admitExecution(path, options.getJobId());
                execution.requireUnclaimedUpdate();
                withoutVerifier = !execution.hasVerifier();
                updateInstallPersistance(shFile.getName(), options);
                try {
                    execution.runUpdate();
                } catch (IOException | RuntimeException e) {
                    throw new SystemUpdateUncertainException(e);
                }
            }
        } catch (IOException e) {
            throw new KuraProcessExecutionErrorException(e, "SystemUpdate publication is unavailable");
        }
        if (withoutVerifier) {
            installCompleteAsync(options, shFile.getName());
        }
    }

    public static final class SystemUpdateUncertainException extends KuraException {

        private static final long serialVersionUID = 1L;

        private SystemUpdateUncertainException(Throwable cause) {
            super(KuraErrorCode.PROCESS_EXECUTION_ERROR, cause, "SystemUpdate completion is UNKNOWN");
        }
    }

    public void installUnknownAsync(DeploymentPackageOptions options, String dpName) {
        KuraInstallPayload notify = new KuraInstallPayload(options.getClientId());
        notify.setTimestamp(new Date());
        notify.setInstallStatus(InstallStatus.UNKNOWN.getStatusString());
        notify.setJobId(options.getJobId());
        notify.setDpName(dpName);
        this.callback.publishMessage(options, notify, RESOURCE_INSTALL);
    }

    public void installInProgressSyncMessage(KuraResponsePayload respPayload) {
        respPayload.setTimestamp(new Date());
        respPayload.addMetric(KuraInstallPayload.METRIC_INSTALL_STATUS, InstallStatus.IN_PROGRESS.getStatusString());
        respPayload.addMetric(KuraInstallPayload.METRIC_DP_NAME, this.options.getDpName());
        respPayload.addMetric(KuraInstallPayload.METRIC_DP_VERSION, this.options.getDpVersion());
    }

    public void installIdleSyncMessage(KuraResponsePayload respPayload) {
        respPayload.setTimestamp(new Date());
        respPayload.addMetric(KuraInstallPayload.METRIC_INSTALL_STATUS, InstallStatus.IDLE.getStatusString());
    }

    public void installCompleteAsync(DeploymentPackageOptions options, String dpName) {
        KuraInstallPayload notify = new KuraInstallPayload(options.getClientId());
        notify.setTimestamp(new Date());
        notify.setInstallStatus(InstallStatus.COMPLETED.getStatusString());
        notify.setJobId(options.getJobId());
        notify.setDpName(dpName); // Probably split dpName and dpVersion?
        notify.setInstallProgress(PROGRESS_COMPLETE);

        this.callback.publishMessage(options, notify, RESOURCE_INSTALL);
    }

    public void installFailedAsync(DeploymentPackageInstallOptions options, String dpName, Exception e) {
        KuraInstallPayload notify = new KuraInstallPayload(options.getClientId());
        notify.setTimestamp(new Date());
        notify.setInstallStatus(InstallStatus.FAILED.getStatusString());
        notify.setJobId(options.getJobId());
        notify.setDpName(dpName); // Probably split dpName and dpVersion?
        notify.setInstallProgress(0);
        if (e != null) {
            notify.setErrorMessage(e.getMessage());
        }

        this.callback.publishMessage(options, notify, RESOURCE_INSTALL);
    }

    public void sendInstallConfirmations(String notificationPublisherPid,
            CloudNotificationPublisher notificationPublisher) {
        File[] entries = new File(this.installVerifDir).listFiles();
        if (entries == null) {
            return;
        }
        for (File entry : entries) {
            String name = entry.getName();
            Path path = entry.toPath();
            if (name.endsWith(".sh" + SystemUpdatePublication.VERIFIER_SUFFIX)
                    && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                try (SystemUpdatePublication publication = SystemUpdatePublication.openVerifier(path)) {
                    SystemUpdateExecution execution = publication.admitVerification();
                    if (execution.canVerify()) {
                        publishAfterVerification(notificationPublisherPid, notificationPublisher, name, execution);
                    }
                } catch (IOException | RuntimeException e) {
                    logger.warn("SystemUpdate verifier is held for local inspection: {}", name, e);
                }
            }
        }
    }

    private void publishAfterVerification(String publisherPid, CloudNotificationPublisher publisher, String name,
            SystemUpdateExecution execution) throws IOException {
        String script = name.substring(0, name.length() - SystemUpdatePublication.VERIFIER_SUFFIX.length());
        Path metadataPath = Path.of(this.installPersistanceDir).resolve(script + PERSISTANCE_SUFFIX);
        if (!DownloadFileUtilities.existsAsRegularFile(metadataPath)) {
            throw new IOException("Original SystemUpdate notification document is missing");
        }
        Properties metadata = new Properties();
        try (var input = Files.newInputStream(metadataPath, LinkOption.NOFOLLOW_LINKS)) {
            metadata.load(input);
        }
        if (!Long.toString(execution.jobId()).equals(metadata.getProperty(DeploymentPackageOptions.METRIC_JOB_ID))
                || !script.equals(metadata.getProperty(PERSISTANCE_FILE_NAME))) {
            throw new IOException("SystemUpdate notification document differs from the original job");
        }
        if (!publisherPid.equals(metadata.getProperty(DeploymentPackageOptions.NOTIFICATION_PUBLISHER_PID_KEY))) {
            return;
        }
        var options = new DeploymentPackageDownloadOptions(
                metadata.getProperty(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_URI),
                metadata.getProperty(DeploymentPackageOptions.METRIC_DP_NAME),
                metadata.getProperty(DeploymentPackageOptions.METRIC_DP_VERSION));
        options.setJobId(execution.jobId());
        options.setClientId(metadata.getProperty(DeploymentPackageOptions.METRIC_DP_CLIENT_ID));
        options.setRequestClientId(metadata.getProperty(CloudDeploymentHandlerV2.METRIC_REQUESTER_CLIENT_ID));
        options.setNotificationPublisherPid(publisherPid);
        options.setNotificationPublisher(publisher);
        try {
            execution.runVerifier();
        } catch (IOException | RuntimeException e) {
            installUnknownAsync(options, script);
            throw e;
        }
        installCompleteAsync(options, script);
    }

    private DeploymentPackage installDeploymentPackageInternal(File fileReference)
            throws DeploymentException, IOException {

        DeploymentPackage dp = null;
        File downloadedFile = fileReference;
        StringBuilder dpPersistentFilePath = new StringBuilder();

        try (InputStream dpInputStream = new FileInputStream(downloadedFile);) {

            dp = this.deploymentAdmin.installDeploymentPackage(dpInputStream);

            dpPersistentFilePath.append(this.packagesPath);
            dpPersistentFilePath.append(File.separator);
            dpPersistentFilePath
                    .append(FileUtilities.getFileName(dp.getName(), dp.getVersion().toString(), ".dp", "_"));
            File dpPersistentFile = new File(dpPersistentFilePath.toString());
            
            boolean isDownloadedInPersistentPath = downloadedFile.getCanonicalPath()
                    .equals(dpPersistentFile.getCanonicalPath());

            if (!isDownloadedInPersistentPath) {
                logger.info("Moving downloaded DP from '{}' to '{}'.", downloadedFile.getCanonicalPath(),
                        dpPersistentFile.getCanonicalPath());
                Files.deleteIfExists(dpPersistentFile.toPath());
                FileUtils.moveFile(downloadedFile, dpPersistentFile);
            }

            addPackageToConfFile(dp.getName(), "file:" + dpPersistentFilePath.toString());
        } catch (IOException ex) {
            logger.error("Unable to move downloaded DP from '" + downloadedFile.getCanonicalPath() + "' to '"
                    + dpPersistentFilePath.toString() + "'.", ex);
            throw ex;
        } finally {
            if (!downloadedFile.getCanonicalPath().equals(dpPersistentFilePath.toString())) {
                downloadedFile.delete();
            }
        }

        return dp;
    }

    private void updateInstallPersistance(String fileName, DeploymentPackageOptions options) throws IOException {
        Properties metadata = new Properties();
        metadata.setProperty(DeploymentPackageOptions.METRIC_DP_CLIENT_ID, options.getClientId());
        metadata.setProperty(DeploymentPackageOptions.METRIC_JOB_ID, Long.toString(options.getJobId()));
        metadata.setProperty(DeploymentPackageOptions.METRIC_DP_NAME, fileName);
        metadata.setProperty(DeploymentPackageOptions.METRIC_DP_VERSION, options.getDpVersion());
        metadata.setProperty(CloudDeploymentHandlerV2.METRIC_REQUESTER_CLIENT_ID, options.getRequestClientId());
        metadata.setProperty(PERSISTANCE_FILE_NAME, fileName);
        metadata.setProperty(DeploymentPackageOptions.NOTIFICATION_PUBLISHER_PID_KEY,
                options.getNotificationPublisherPid());

        Path directory = Path.of(this.installPersistanceDir);
        Path temporary = Files.createTempFile(directory, ".install-", ".pending");
        try {
            try (var output = new FileOutputStream(temporary.toFile())) {
                metadata.store(output, null);
                output.flush();
                output.getFD().sync();
            }
            Files.move(temporary, directory.resolve(fileName + PERSISTANCE_SUFFIX), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel descriptor = FileChannel.open(directory, StandardOpenOption.READ)) {
                descriptor.force(true);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void addPackageToConfFile(String packageName, String packageUrl) {
        Properties deployedPackages = getDeployedPackages();
        deployedPackages.setProperty(packageName, packageUrl);

        if (this.dpaConfPath == null) {
            logger.warn(MESSAGE_CONFIGURATION_FILE_NOT_SPECIFIED);
            return;
        }

        try (FileOutputStream fos = new FileOutputStream(this.dpaConfPath);) {
            deployedPackages.store(fos, null);
            fos.flush();
            fos.getFD().sync();
        } catch (IOException e) {
            logger.error("Error writing package configuration file", e);
        }
    }

    public void removePackageFromConfFile(String packageName) {
        Properties deployedPackages = getDeployedPackages();
        deployedPackages.remove(packageName);

        if (this.dpaConfPath == null) {
            logger.warn(MESSAGE_CONFIGURATION_FILE_NOT_SPECIFIED);
            return;
        }

        try (FileOutputStream fos = new FileOutputStream(this.dpaConfPath)) {
            deployedPackages.store(fos, null);
            fos.flush();
            fos.getFD().sync();
        } catch (IOException e) {
            logger.error("Error writing package configuration file", e);
        }
    }

}
