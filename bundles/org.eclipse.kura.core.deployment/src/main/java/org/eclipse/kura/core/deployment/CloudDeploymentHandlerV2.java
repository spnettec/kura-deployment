/*******************************************************************************
 * Copyright (c) 2011, 2021 Eurotech and/or its affiliates and others
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *  Eurotech
 *  Red Hat Inc
 *******************************************************************************/
package org.eclipse.kura.core.deployment;

import static java.util.Objects.nonNull;
import static org.eclipse.kura.cloudconnection.request.RequestHandlerContextConstants.NOTIFICATION_PUBLISHER_PID;
import static org.eclipse.kura.cloudconnection.request.RequestHandlerMessageConstants.ARGS_KEY;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.io.UnsupportedEncodingException;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.apache.commons.io.Charsets;
import org.eclipse.kura.KuraErrorCode;
import org.eclipse.kura.KuraException;
import org.eclipse.kura.cloudconnection.message.KuraMessage;
import org.eclipse.kura.cloudconnection.publisher.CloudNotificationPublisher;
import org.eclipse.kura.cloudconnection.request.RequestHandler;
import org.eclipse.kura.cloudconnection.request.RequestHandlerContext;
import org.eclipse.kura.cloudconnection.request.RequestHandlerRegistry;
import org.eclipse.kura.configuration.ConfigurableComponent;
import org.eclipse.kura.core.deployment.download.DeploymentPackageDownloadOptions;
import org.eclipse.kura.core.deployment.download.DownloadCountingOutputStream;
import org.eclipse.kura.core.deployment.download.DownloadFileUtilities;
import org.eclipse.kura.core.deployment.download.impl.DownloadImpl;
import org.eclipse.kura.core.deployment.hook.DeploymentHookManager;
import org.eclipse.kura.core.deployment.hook.DeploymentHookOutcomeUncertainException;
import org.eclipse.kura.core.deployment.install.DeploymentPackageInstallOptions;
import org.eclipse.kura.core.deployment.install.InstallImpl;
import org.eclipse.kura.core.deployment.install.KuraInstallPayload;
import org.eclipse.kura.core.deployment.uninstall.DeploymentPackageUninstallOptions;
import org.eclipse.kura.core.deployment.uninstall.UninstallImpl;
import org.eclipse.kura.core.inventory.resources.SystemBundle;
import org.eclipse.kura.core.inventory.resources.SystemBundles;
import org.eclipse.kura.core.inventory.resources.SystemDeploymentPackage;
import org.eclipse.kura.core.inventory.resources.SystemDeploymentPackages;
import org.eclipse.kura.data.DataTransportService;
import org.eclipse.kura.deployment.hook.DeploymentHook;
import org.eclipse.kura.internal.deployment.registry.CloudDeploymentReceipt.Outcome;
import org.eclipse.kura.core.deployment.uninstall.KuraUninstallPayload;
import org.eclipse.kura.marshalling.Marshaller;
import org.eclipse.kura.message.KuraPayload;
import org.eclipse.kura.message.KuraResponsePayload;
import org.eclipse.kura.ssl.SslManagerService;
import org.eclipse.kura.system.SystemAdminService;
import org.eclipse.kura.system.SystemService;
import org.eclipse.kura.util.service.ServiceUtil;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.BundleException;
import org.osgi.framework.Constants;
import org.osgi.framework.Filter;
import org.osgi.framework.InvalidSyntaxException;
import org.osgi.framework.ServiceReference;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.deploymentadmin.BundleInfo;
import org.osgi.service.deploymentadmin.DeploymentAdmin;
import org.osgi.service.deploymentadmin.DeploymentPackage;
import org.osgi.util.tracker.ServiceTracker;
import org.osgi.util.tracker.ServiceTrackerCustomizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CloudDeploymentHandlerV2 implements ConfigurableComponent, RequestHandler {

    private final class CloudNotificationPublisherTrackerCustomizer
            implements ServiceTrackerCustomizer<CloudNotificationPublisher, CloudNotificationPublisher> {

        @Override
        public CloudNotificationPublisher addingService(final ServiceReference<CloudNotificationPublisher> reference) {
            CloudNotificationPublisher publisher = CloudDeploymentHandlerV2.this.bundleContext.getService(reference);
            if (publisher == null) {
                return null;
            }
            String notificationPublisherPid = (String) reference.getProperty("kura.service.pid");
            String endpoint = (String) reference.getProperty(DeploymentPackageOptions.NOTIFICATION_PUBLISHER_ENDPOINT_KEY);
            CloudDeploymentHandlerV2.this.installImplementation.sendInstallConfirmations(notificationPublisherPid,
                    endpoint, publisher);
            return publisher;
        }

        @Override
        public void modifiedService(final ServiceReference<CloudNotificationPublisher> reference,
                final CloudNotificationPublisher service) {
            // Not needed
        }

        @Override
        public void removedService(final ServiceReference<CloudNotificationPublisher> reference,
                final CloudNotificationPublisher service) {
            CloudDeploymentHandlerV2.this.bundleContext.ungetService(reference);
        }
    }

    private static final Logger logger = LoggerFactory.getLogger(CloudDeploymentHandlerV2.class);
    public static final String APP_ID = "DEPLOY-V2";

    public static final String RESOURCE_PACKAGES = "packages";
    public static final String RESOURCE_BUNDLES = "bundles";

    private static final String CANNOT_FIND_RESOURCE_MESSAGE = "Cannot find resource with name: {}";
    private static final String NONE_RESOURCE_FOUND_MESSAGE = "Expected one resource but found none";
    private static final String BAD_REQUEST_TOPIC_MESSAGE = "Bad request topic: {}";

    /* EXEC */
    public static final String RESOURCE_DOWNLOAD = "download";
    public static final String RESOURCE_INSTALL = "install";
    public static final String RESOURCE_UNINSTALL = "uninstall";
    public static final String RESOURCE_CANCEL = "cancel";
    public static final String RESOURCE_START = "start";
    public static final String RESOURCE_STOP = "stop";

    /* Metrics in the REPLY to RESOURCE_DOWNLOAD */
    public static final String METRIC_DOWNLOAD_STATUS = "download.status";
    public static final String METRIC_REQUESTER_CLIENT_ID = "requester.client.id";

    private static final String MESSAGE_TYPE_KEY = "messageType";

    private static final String REQUESTOR_CLIENT_ID_KEY = "requestorClientId";

    private static final String APP_ID_KEY = "appId";

    private static volatile String pendingPackageUrl = null;
    private static DownloadImpl downloadImplementation;
    private InstallImpl installImplementation;

    private CloudDeploymentHandlerV2Options componentOptions;

    private SslManagerService sslManagerService;
    private DeploymentAdmin deploymentAdmin;
    private SystemService systemService;
    private volatile SystemAdminService systemAdminService;
    private DeploymentHookManager deploymentHookManager;

    private static java.util.concurrent.ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

    private Future<?> downloaderFuture;
    private Future<?> installerFuture;

    private BundleContext bundleContext;

    private DataTransportService dataTransportService;

    private DeploymentPackageDownloadOptions downloadOptions;

    private volatile DeploymentPackageOptions activeMaintenance;
    private boolean deactivated;
    private boolean maintenanceRunning;
    private String installVerificationDir;
    private Long maxDownloadSizeBytes;

    static final String MAX_DOWNLOAD_SIZE_PROPNAME = "file.transfer.size.max";
    public static final long MAX_DOWNLOAD_SIZE_DEFAULT = 1_048_576 * 25L; // 25MB

    private ServiceTrackerCustomizer<CloudNotificationPublisher, CloudNotificationPublisher> cloudPublisherTrackerCustomizer;

    private ServiceTracker<CloudNotificationPublisher, CloudNotificationPublisher> cloudPublisherTracker;

    // ----------------------------------------------------------------
    //
    // Dependencies
    //
    // ----------------------------------------------------------------

    public void setSslManagerService(SslManagerService sslManagerService) {
        this.sslManagerService = sslManagerService;
    }

    public void unsetSslManagerService(SslManagerService sslManagerService) {
        if (this.sslManagerService == sslManagerService) {
            this.sslManagerService = null;
        }
    }

    protected void setDeploymentAdmin(DeploymentAdmin deploymentAdmin) {
        this.deploymentAdmin = deploymentAdmin;
    }

    protected void unsetDeploymentAdmin(DeploymentAdmin deploymentAdmin) {
        this.deploymentAdmin = null;
    }

    public void setDataTransportService(DataTransportService dataTransportService) {
        this.dataTransportService = dataTransportService;
    }

    public void unsetDataTransportService(DataTransportService dataTransportService) {
        this.dataTransportService = null;
    }

    public void setSystemService(SystemService systemService) {
        this.systemService = systemService;
    }

    public void unsetSystemService(SystemService systemService) {
        this.systemService = null;
    }

    public void setDeploymentHookManager(DeploymentHookManager deploymentHookManager) {
        this.deploymentHookManager = deploymentHookManager;
    }

    public void unsetDeploymentHookManager(DeploymentHookManager deploymentHookManager) {
        this.deploymentHookManager = null;
    }

    public void setRequestHandlerRegistry(RequestHandlerRegistry requestHandlerRegistry) {
        try {
            requestHandlerRegistry.registerRequestHandler(APP_ID, this);
        } catch (KuraException e) {
            logger.info("Unable to register cloudlet {} in {}", APP_ID, requestHandlerRegistry.getClass().getName());
        }
    }

    public void unsetRequestHandlerRegistry(RequestHandlerRegistry requestHandlerRegistry) {
        try {
            requestHandlerRegistry.unregister(APP_ID);
        } catch (KuraException e) {
            logger.info("Unable to register cloudlet {} in {}", APP_ID, requestHandlerRegistry.getClass().getName());
        }
    }

    public void setSystemAdminService(SystemAdminService service) {
        this.systemAdminService = service;
    }

    public void unsetSystemAdminService(SystemAdminService service) {
        if (this.systemAdminService == service) {
            this.systemAdminService = null;
        }
    }

    public void rebootAfterDeployment(int delayMillis) {
        try {
            Thread.sleep(delayMillis);
            SystemAdminService service = this.systemAdminService;
            if (service != null) {
                service.reboot();
            } else {
                logger.warn("System administration service unavailable for requested reboot");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.info("Interrupted before submitting the deployment reboot request");
        } catch (RuntimeException e) {
            logger.error("Error submitting the deployment reboot request", e);
        }
    }

    // ----------------------------------------------------------------
    //
    // Activation APIs
    //
    // ----------------------------------------------------------------

    protected void activate(ComponentContext componentContext, Map<String, Object> properties) {
        logger.info("Cloud Deployment v2 is starting");
        this.bundleContext = componentContext.getBundleContext();

        CloudDeploymentHandlerOptions options = new CloudDeploymentHandlerOptions(
                CloudDeploymentHandlerV2.this.systemService.getProperties());

        String dpaConfPath = options.getDpaConfigurationFilePath();
        String packagesPath = options.getPackagesPath();
        String kuraDataDir = options.getKuraDataDir();

        this.installImplementation = new InstallImpl(CloudDeploymentHandlerV2.this, kuraDataDir);
        this.installImplementation.setPackagesPath(packagesPath);
        this.installImplementation.setDpaConfPath(dpaConfPath);
        this.installImplementation.setDeploymentAdmin(CloudDeploymentHandlerV2.this.deploymentAdmin);

        this.cloudPublisherTrackerCustomizer = new CloudNotificationPublisherTrackerCustomizer();
        initCloudPublisherTracking();

        updated(properties);
        synchronized (this) {
            this.deactivated = false;
        }
    }

    protected void updated(Map<String, Object> properties) {
        this.componentOptions = new CloudDeploymentHandlerV2Options(properties);
        final Properties associations = new Properties();
        try {
            associations.load(new StringReader(this.componentOptions.getHookAssociations()));
        } catch (Exception e) {
            logger.warn("failed to parse hook associations from configuration", e);
        }
        this.deploymentHookManager.updateAssociations(associations);

        this.installVerificationDir = this.installImplementation.getVerificationDirectory();
    }

    protected void deactivate(ComponentContext componentContext) {
        logger.info("Bundle {} is deactivating!", APP_ID);
        if (this.downloaderFuture != null) {
            this.downloaderFuture.cancel(true);
        }

        synchronized (this) {
            this.deactivated = true;
            if (this.installerFuture != null) {
                this.installerFuture.cancel(true);
            }
            if (!this.maintenanceRunning) {
                this.activeMaintenance = null;
            }
        }

        if (nonNull(this.cloudPublisherTracker)) {
            this.cloudPublisherTracker.close();
        }

        this.bundleContext = null;
    }

    // ----------------------------------------------------------------
    //
    // Public methods
    //
    // ----------------------------------------------------------------

    public void publishMessage(DeploymentPackageOptions options, KuraPayload messagePayload, String messageType) {
        try {
            Map<String, Object> properties = new HashMap<>();
            properties.put(APP_ID_KEY, APP_ID);
            properties.put(MESSAGE_TYPE_KEY, messageType);
            properties.put(REQUESTOR_CLIENT_ID_KEY, options.getRequestClientId());

            KuraMessage message = new KuraMessage(messagePayload, properties);

            CloudNotificationPublisher notificationPublisher = options.getNotificationPublisher();
            if (notificationPublisher != null) {
                notificationPublisher.publish(message);
            }
        } catch (KuraException e) {
            logger.error("Error publishing response for command {}", messageType, e);
        }
    }

    // ----------------------------------------------------------------
    //
    // Protected methods
    //
    // ----------------------------------------------------------------

    @SuppressWarnings("unchecked")
    @Override
    public KuraMessage doGet(RequestHandlerContext requestContext, KuraMessage reqMessage) throws KuraException {

        Object requestObject = reqMessage.getProperties().get(ARGS_KEY.value());
        List<String> resources;
        if (requestObject instanceof List) {
            resources = (List<String>) requestObject;
        } else {
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }

        if (resources.isEmpty()) {
            logger.error(BAD_REQUEST_TOPIC_MESSAGE, resources);
            logger.error(NONE_RESOURCE_FOUND_MESSAGE);
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }

        KuraPayload resPayload;
        if (resources.get(0).equals(RESOURCE_DOWNLOAD)) {
            resPayload = doGetDownload();
        } else if (resources.get(0).equals(RESOURCE_INSTALL)) {
            if (resources.size() == 2 && "result".equals(resources.get(1))) {
                var options = new DeploymentPackageUninstallOptions(reqMessage.getPayload());
                options.setClientId(this.dataTransportService.getClientId());
                setNotificationPublisher(requestContext, options);
                try {
                    boolean systemUpdate = Boolean.TRUE.equals(reqMessage.getPayload()
                            .getMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE));
                    Outcome outcome = systemUpdate
                            ? this.installImplementation.inspectSystemUpdate(options, this.componentOptions.getDownloadsDirectory())
                            : this.installImplementation.installReceipt(options).inspect();
                    resPayload = installResult(options, outcome);
                } catch (IOException failure) {
                    throw KuraException.internalError(failure);
                }
            } else {
                resPayload = doGetInstall();
            }
        } else if (resources.get(0).equals(RESOURCE_UNINSTALL)) {
            var options = new DeploymentPackageUninstallOptions(reqMessage.getPayload());
            options.setClientId(this.dataTransportService.getClientId());
            setNotificationPublisher(requestContext, options);
            try {
                Outcome outcome = this.installImplementation.uninstallReceipt(options).inspect();
                if (outcome == Outcome.ABSENT) {
                    throw new KuraException(KuraErrorCode.NOT_FOUND);
                }
                var result = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
                result.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, options.getJobId());
                result.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, options.getDpName());
                result.addMetric(KuraUninstallPayload.METRIC_UNINSTALL_STATUS, outcome.name());
                resPayload = result;
            } catch (IOException mismatch) {
                throw KuraException.internalError(mismatch);
            }
        } else if (resources.get(0).equals(RESOURCE_PACKAGES)) {
            resPayload = doGetPackages();
        } else if (resources.get(0).equals(RESOURCE_BUNDLES)) {
            resPayload = doGetBundles();
        } else {
            logger.error(BAD_REQUEST_TOPIC_MESSAGE, resources);
            logger.error(CANNOT_FIND_RESOURCE_MESSAGE, resources.get(0));
            throw new KuraException(KuraErrorCode.NOT_FOUND);
        }

        return new KuraMessage(resPayload);
    }

    @SuppressWarnings("unchecked")
    @Override
    public KuraMessage doExec(RequestHandlerContext requestContext, KuraMessage reqMessage) throws KuraException {

        Object requestObject = reqMessage.getProperties().get(ARGS_KEY.value());
        List<String> resources;
        if (requestObject instanceof List) {
            resources = (List<String>) requestObject;
        } else {
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }

        if (resources.isEmpty()) {
            logger.error(BAD_REQUEST_TOPIC_MESSAGE, resources);
            logger.error(NONE_RESOURCE_FOUND_MESSAGE);
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }

        KuraPayload reqPayload = reqMessage.getPayload();
        KuraPayload resPayload;
        if (resources.get(0).equals(RESOURCE_DOWNLOAD)) {
            resPayload = doExecDownload(requestContext, reqPayload);
        } else if (resources.get(0).equals(RESOURCE_INSTALL)) {
            resPayload = doExecInstall(requestContext, reqPayload);
        } else if (resources.get(0).equals(RESOURCE_UNINSTALL)) {
            resPayload = doExecUninstall(requestContext, reqPayload);
        } else if (resources.get(0).equals(RESOURCE_START)) {
            String bundleId = resources.size() >= 2 ? resources.get(1) : null; // no checking is done before
            resPayload = doExecStartStopBundle(true, bundleId);
        } else if (resources.get(0).equals(RESOURCE_STOP)) {
            String bundleId = resources.size() >= 2 ? resources.get(1) : null; // no checking is done before
            resPayload = doExecStartStopBundle(false, bundleId);
        } else {
            logger.error(BAD_REQUEST_TOPIC_MESSAGE, resources);
            logger.error(CANNOT_FIND_RESOURCE_MESSAGE, resources.get(0));
            throw new KuraException(KuraErrorCode.NOT_FOUND);
        }
        return new KuraMessage(resPayload);
    }

    @SuppressWarnings("unchecked")
    @Override
    public KuraMessage doDel(RequestHandlerContext requestContext, KuraMessage reqMessage) throws KuraException {

        Object requestObject = reqMessage.getProperties().get(ARGS_KEY.value());
        List<String> resources;
        if (requestObject instanceof List) {
            resources = (List<String>) requestObject;
        } else {
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }

        if (resources.isEmpty()) {
            logger.error(BAD_REQUEST_TOPIC_MESSAGE, resources);
            logger.error(NONE_RESOURCE_FOUND_MESSAGE);
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }

        KuraPayload resPayload;
        if (resources.get(0).equals(RESOURCE_DOWNLOAD)) {
            resPayload = doDelDownload();
        } else {
            logger.error(BAD_REQUEST_TOPIC_MESSAGE, resources);
            logger.error(CANNOT_FIND_RESOURCE_MESSAGE, resources.get(0));
            throw new KuraException(KuraErrorCode.NOT_FOUND);
        }
        return new KuraMessage(resPayload);
    }

    protected DownloadImpl createDownloadImpl(final DeploymentPackageDownloadOptions options) {
        return new DownloadImpl(options, this);
    }

    protected UninstallImpl createUninstallImpl() {
        return new UninstallImpl(this, this.deploymentAdmin, this.installImplementation);
    }

    protected File getDpDownloadFile(final DeploymentPackageInstallOptions options) throws IOException {
        return DownloadFileUtilities.getDpDownloadFile(options);
    }

    // ----------------------------------------------------------------
    //
    // Private methods
    //
    // ----------------------------------------------------------------

    private void initCloudPublisherTracking() {
        String filterString = String.format("(%s=%s)", Constants.OBJECTCLASS,
                CloudNotificationPublisher.class.getName());
        Filter filter = null;
        try {
            filter = this.bundleContext.createFilter(filterString);
        } catch (InvalidSyntaxException e) {
            logger.error("Filter setup exception ", e);
        }
        this.cloudPublisherTracker = new ServiceTracker<>(this.bundleContext, filter,
                this.cloudPublisherTrackerCustomizer);
        this.cloudPublisherTracker.open();
    }

    private KuraPayload doDelDownload() throws KuraException {

        try {
            DownloadCountingOutputStream downloadHelper = downloadImplementation.getDownloadHelper();
            if (downloadHelper != null) {
                downloadHelper.cancelDownload();
                downloadImplementation.deleteDownloadedFile();
            }
        } catch (Exception ex) {
            String errMsg = "Error cancelling download!";
            logger.warn(errMsg, ex);
            throw new KuraException(KuraErrorCode.PROCESS_EXECUTION_ERROR); // TODO:review exception code
        }

        return new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
    }

    private void checkHook(DeploymentPackageInstallOptions options) {
        if (options.getRequestType() != null && options.getDeploymentHook() == null) {
            throw new IllegalStateException("No DeploymentHook is currently associated to request type "
                    + options.getRequestType() + ", aborting operation");
        }
    }

    private void prepareExecutionOptions(DeploymentPackageOptions options) throws KuraException {
        if (options.isReboot() && options.getRebootDelay() < 0) {
            throw new KuraException(KuraErrorCode.BAD_REQUEST, "Reboot delay must be non-negative");
        }
        options.setClientId(this.dataTransportService.getClientId());
    }

    private KuraPayload doExecDownload(RequestHandlerContext requestContext, KuraPayload request) throws KuraException {

        KuraResponsePayload response = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);

        final DeploymentPackageDownloadOptions options;
        try {
            options = new DeploymentPackageDownloadOptions(request, this.deploymentHookManager,
                    this.componentOptions.getDownloadsDirectory());
            prepareExecutionOptions(options);
        } catch (Exception ex) {
            logger.info("Malformed download request!");
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }
        try {
            checkHook(options);
        } catch (Exception ex) {
            logger.warn(ex.getMessage());
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }

        if (pendingPackageUrl != null) {
            logger.info("Another deployment package download is pending");

            response.setResponseCode(KuraResponsePayload.RESPONSE_CODE_ERROR);
            response.setTimestamp(new Date());
            response.addMetric(METRIC_DOWNLOAD_STATUS, DownloadStatus.IN_PROGRESS.getStatusString());
            try {
                response.setBody("Another resource is already in download".getBytes("UTF-8"));
            } catch (UnsupportedEncodingException e) {
            }
            return response;
        }

        this.downloadOptions = options;
        downloadImplementation = createDownloadImpl(options);
        downloadImplementation.setVerificationDirectory(this.installVerificationDir);

        boolean alreadyDownloaded = false;

        try {
            alreadyDownloaded = !options.isDownloadForced() && downloadImplementation.isAlreadyDownloaded();
        } catch (KuraException ex) {
            response.setResponseCode(KuraResponsePayload.RESPONSE_CODE_ERROR);
            response.setException(ex);
            response.setTimestamp(new Date());
            try {
                response.setBody("Error checking download status".getBytes("UTF-8"));
            } catch (UnsupportedEncodingException e) {
            }
            return response;
        }

        logger.info("Preparing deployment package download");

        try {
            final DeploymentHook deploymentHook = options.getDeploymentHook();
            if (deploymentHook != null) {
                try {
                    deploymentHook.preDownload(options.getHookRequestContext(), options.getHookProperties());
                } catch (Exception e) {
                    logger.warn("DeploymentHook cancelled operation at preDownload phase");
                    throw e;
                }
            }

            pendingPackageUrl = options.getDeployUri();

            downloadImplementation.setSslManager(this.sslManagerService);
            downloadImplementation.setAlreadyDownloadedFlag(alreadyDownloaded);
            downloadImplementation.setMaxDownloadSizeBytes(getFileDownloadSizeMaxBytes());

            setNotificationPublisher(requestContext, options);

            logger.info("Downloading deployment package");

            this.downloaderFuture = executor.submit(() -> {
                try {

                    downloadImplementation.downloadDeploymentPackageInternal();
                } catch (KuraException e) {
                    logger.warn("Deployment package download failed ({})", e.getCode());
                } finally {
                    pendingPackageUrl = null;
                }
            });

        } catch (Exception e) {
            logger.error("Failed to schedule deployment package download ({})", e.getClass().getSimpleName());

            pendingPackageUrl = null;

            throw new KuraException(KuraErrorCode.PROCESS_EXECUTION_ERROR);
        }

        return response;
    }

    private KuraPayload installResult(DeploymentPackageOptions options, Outcome outcome) throws KuraException {
        if (outcome == Outcome.ABSENT) {
            throw new KuraException(KuraErrorCode.NOT_FOUND);
        }
        var result = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
        result.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, options.getJobId());
        result.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, options.getDpName());
        result.addMetric(KuraInstallPayload.METRIC_INSTALL_STATUS, outcome.name());
        return result;
    }

    private KuraPayload doExecInstall(RequestHandlerContext requestContext, KuraPayload request) throws KuraException {
        final DeploymentPackageInstallOptions options;
        try {
            options = new DeploymentPackageInstallOptions(request, this.deploymentHookManager,
                    this.componentOptions.getDownloadsDirectory());
            prepareExecutionOptions(options);
        } catch (Exception ex) {
            logger.error("Malformed install request!");
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }

        reserveMaintenance(options, false);
        try {
            if (!options.getSystemUpdate()) {
                setNotificationPublisher(requestContext, options);
                Outcome prior = this.installImplementation.priorInstall(options);
                if (prior != Outcome.ABSENT) {
                    releaseMaintenance(options);
                    return installResult(options, prior);
                }
            }
            checkHook(options);
            File dpFile = getDpDownloadFile(options);
            if (!DownloadFileUtilities.existsAsRegularFile(dpFile.toPath())) {
                throw new IOException("The requested download is absent");
            }
            if (options.getSystemUpdate()) {
                this.installImplementation.checkSystemUpdatePublication(dpFile, options.getJobId());
            }

            DeploymentHook hook = options.getDeploymentHook();
            if (hook != null) {
                hook.postDownload(options.getHookRequestContext(), options.getHookProperties());
            }
            if (options.getSystemUpdate()) {
                setNotificationPublisher(requestContext, options);
            }
            submitMaintenance(options, () -> {
                try {
                    runInstall(dpFile, options);
                } catch (KuraException e) {
                    logger.error("Impossible to send an exception message to the cloud platform", e);
                    if (!options.getSystemUpdate()) {
                        dpFile.delete();
                    }
                }
            });
        } catch (DeploymentHookOutcomeUncertainException e) {
            releaseMaintenance(options);
            var response = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
            response.addMetric(KuraInstallPayload.METRIC_INSTALL_STATUS, InstallStatus.UNKNOWN.getStatusString());
            response.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, options.getJobId());
            return response;
        } catch (Exception e) {
            releaseMaintenance(options);
            logger.warn("Could not schedule install for job {}", options.getJobId(), e);
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }
        return new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
    }

    private KuraPayload doExecUninstall(RequestHandlerContext requestContext, KuraPayload request)
            throws KuraException {
        final DeploymentPackageUninstallOptions options;
        try {
            options = new DeploymentPackageUninstallOptions(request);
            prepareExecutionOptions(options);
        } catch (Exception ex) {
            logger.error("Malformed uninstall request!");
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }

        reserveMaintenance(options, false);
        try {
            String packageName = options.getDpName();
            UninstallImpl uninstaller = createUninstallImpl();
            setNotificationPublisher(requestContext, options);
            submitMaintenance(options, () -> {
                try {
                    uninstaller.uninstaller(options, packageName);
                } catch (Exception e) {
                    uninstaller.uninstallFailedAsync(options, packageName, e);
                }
            });
        } catch (Exception e) {
            releaseMaintenance(options);
            logger.warn("Could not schedule uninstall for job {}", options.getJobId(), e);
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }
        return new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
    }

    private void setNotificationPublisher(RequestHandlerContext context, DeploymentPackageOptions options) {
        options.setNotificationPublisher(context.getNotificationPublisher());
        options.setNotificationPublisherPid(context.getContextProperties().get(NOTIFICATION_PUBLISHER_PID.name()));
        options.setNotificationPublisherEndpoint(
                context.getContextProperties().get(DeploymentPackageOptions.NOTIFICATION_PUBLISHER_ENDPOINT_KEY));
    }

    private synchronized void reserveMaintenance(DeploymentPackageOptions options, boolean running) throws KuraException {
        if (this.deactivated || this.activeMaintenance != null) {
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }
        this.activeMaintenance = options;
        this.maintenanceRunning = running;
    }

    private synchronized void submitMaintenance(DeploymentPackageOptions options, Runnable work) throws KuraException {
        if (this.activeMaintenance != options) {
            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        }
        this.installerFuture = executor.submit(() -> {
            if (!startMaintenance(options)) {
                return;
            }
            try {
                work.run();
            } finally {
                releaseMaintenance(options);
            }
        });
    }

    private synchronized boolean startMaintenance(DeploymentPackageOptions options) {
        if (this.activeMaintenance != options) {
            return false;
        }
        this.maintenanceRunning = true;
        return true;
    }

    private synchronized void releaseMaintenance(DeploymentPackageOptions options) {
        if (this.activeMaintenance == options) {
            this.maintenanceRunning = false;
            this.activeMaintenance = null;
        }
    }

    private KuraPayload doExecStartStopBundle(boolean start, String bundleId) throws KuraException {
        if (bundleId == null) {
            logger.info("EXEC start/stop bundle: null bundle ID");

            throw new KuraException(KuraErrorCode.BAD_REQUEST);
        } else {
            Long id = null;
            try {
                id = Long.valueOf(bundleId);
            } catch (NumberFormatException e) {

                logger.error("EXEC start/stop bundle: bad bundle ID format: {}", e);
                throw new KuraException(KuraErrorCode.BAD_REQUEST);
            }

            if (id != null) {

                logger.info("Executing command {}", start ? RESOURCE_START : RESOURCE_STOP);

                Bundle bundle = this.bundleContext.getBundle(id);
                if (bundle == null) {
                    logger.error("Bundle ID {} not found", id);
                    throw new KuraException(KuraErrorCode.BAD_REQUEST);
                } else {
                    try {
                        if (start) {
                            bundle.start();
                        } else {
                            bundle.stop();
                        }
                        logger.info("{} bundle ID {} ({})", start ? "Started" : "Stopped", id,
                                bundle.getSymbolicName());
                    } catch (BundleException e) {
                        logger.error("Failed to {} bundle {}: {}", start ? RESOURCE_START : RESOURCE_STOP, id, e);
                        throw new KuraException(KuraErrorCode.BAD_REQUEST);
                    }
                }
            } // TODO:review this side
        }
        return new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
    }

    private KuraPayload doGetInstall() {
        KuraResponsePayload respPayload = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
        if (this.activeMaintenance instanceof DeploymentPackageInstallOptions options) {
            this.installImplementation.installInProgressSyncMessage(respPayload, options);
        } else {
            this.installImplementation.installIdleSyncMessage(respPayload);
        }
        return respPayload;
    }

    private KuraPayload doGetDownload() {
        KuraResponsePayload respPayload = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
        if (pendingPackageUrl != null) { // A download is pending
            DownloadCountingOutputStream downloadHelper = downloadImplementation.getDownloadHelper();
            DownloadImpl.downloadInProgressSyncMessage(respPayload, downloadHelper, this.downloadOptions);
        } else { // No pending downloads
            DownloadImpl.downloadAlreadyDoneSyncMessage(respPayload); // is it right? Do we remove the last object
        }

        return respPayload;
    }

    private KuraPayload doGetPackages() {
        DeploymentPackage[] dps = this.deploymentAdmin.listDeploymentPackages();
        SystemDeploymentPackages xdps = new SystemDeploymentPackages();
        SystemDeploymentPackage[] axdp = new SystemDeploymentPackage[dps.length];

        for (int i = 0; i < dps.length; i++) {
            DeploymentPackage dp = dps[i];

            SystemDeploymentPackage xdp = new SystemDeploymentPackage(dp.getName(), dp.getVersion().toString());

            BundleInfo[] bis = dp.getBundleInfos();
            SystemBundle[] axbi = new SystemBundle[bis.length];

            for (int j = 0; j < bis.length; j++) {

                BundleInfo bi = bis[j];
                SystemBundle xb = new SystemBundle(bi.getSymbolicName(), bi.getVersion().toString());

                axbi[j] = xb;
            }

            xdp.setBundleInfos(axbi);

            axdp[i] = xdp;
        }

        xdps.setDeploymentPackages(axdp);

        KuraResponsePayload respPayload = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
        try {
            String s = marshal(xdps);
            respPayload.setTimestamp(new Date());
            respPayload.setBody(s.getBytes(Charsets.UTF_8));
        } catch (Exception e) {
            logger.error("Error getting resource {}: {}", RESOURCE_PACKAGES, e);
        }
        return respPayload;
    }

    private KuraPayload doGetBundles() {
        Bundle[] bundles = this.bundleContext.getBundles();
        SystemBundles xmlBundles = new SystemBundles();
        SystemBundle[] axb = new SystemBundle[bundles.length];

        for (int i = 0; i < bundles.length; i++) {

            Bundle bundle = bundles[i];
            SystemBundle xmlBundle = new SystemBundle(bundle.getSymbolicName(), bundle.getVersion().toString());

            xmlBundle.setId(bundle.getBundleId());

            int state = bundle.getState();

            switch (state) {
            case Bundle.UNINSTALLED:
                xmlBundle.setState("UNINSTALLED");
                break;

            case Bundle.INSTALLED:
                xmlBundle.setState("INSTALLED");
                break;

            case Bundle.RESOLVED:
                xmlBundle.setState("RESOLVED");
                break;

            case Bundle.STARTING:
                xmlBundle.setState("STARTING");
                break;

            case Bundle.STOPPING:
                xmlBundle.setState("STOPPING");
                break;

            case Bundle.ACTIVE:
                xmlBundle.setState("ACTIVE");
                break;

            default:
                xmlBundle.setState(String.valueOf(state));
            }

            axb[i] = xmlBundle;
        }

        xmlBundles.setBundles(axb);

        KuraResponsePayload respPayload = new KuraResponsePayload(KuraResponsePayload.RESPONSE_CODE_OK);
        try {
            String s = marshal(xmlBundles);
            respPayload.setTimestamp(new Date());
            respPayload.setBody(s.getBytes(Charsets.UTF_8));
        } catch (Exception e) {
            logger.error("Error getting resource {}", RESOURCE_BUNDLES, e);
        }
        return respPayload;
    }

    public void installDownloadedFile(File dpFile, DeploymentPackageInstallOptions options) throws KuraException {
        try {
            reserveMaintenance(options, true);
        } catch (KuraException busy) {
            this.installImplementation.installFailedAsync(options, dpFile.getName(), busy);
            return;
        }
        try {
            runInstall(dpFile, options);
        } finally {
            releaseMaintenance(options);
        }
    }

    private void runInstall(File dpFile, DeploymentPackageInstallOptions options) throws KuraException {
        try {
            if (options.getSystemUpdate()) {
                this.installImplementation.installSh(options, dpFile);
            } else if (!this.installImplementation.installDpAndReport(options, dpFile)) {
                return;
            }
            final DeploymentHook hook = options.getDeploymentHook();
            if (hook != null) {
                hook.postInstall(options.getHookRequestContext(), options.getHookProperties());
            }
        } catch (InstallImpl.SystemUpdateUncertainException e) {
            logger.warn("SystemUpdate outcome is UNKNOWN for its original job {}", options.getJobId(), e);
            this.installImplementation.installUnknownAsync(options, dpFile.getName());
        } catch (Exception e) {
            logger.info("Install exception");
            this.installImplementation.installFailedAsync(options, dpFile.getName(), e);
        }
    }

    private ServiceReference<Marshaller>[] getXmlMarshallers() {
        String filterString = String.format("(&(kura.service.pid=%s))",
                "org.eclipse.kura.xml.marshaller.unmarshaller.provider");
        return ServiceUtil.getServiceReferences(this.bundleContext, Marshaller.class, filterString);
    }

    private void ungetServiceReferences(final ServiceReference<?>[] refs) {
        ServiceUtil.ungetServiceReferences(this.bundleContext, refs);
    }

    protected String marshal(Object object) {
        String result = null;
        ServiceReference<Marshaller>[] marshallerSRs = getXmlMarshallers();
        try {
            for (final ServiceReference<Marshaller> marshallerSR : marshallerSRs) {
                Marshaller marshaller = this.bundleContext.getService(marshallerSR);
                result = marshaller.marshal(object);
                if (result != null) {
                    break;
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to marshal configuration.");
        } finally {
            ungetServiceReferences(marshallerSRs);
        }
        return result;
    }

    private long getFileDownloadSizeMaxBytes() {
        if (this.maxDownloadSizeBytes != null) {
            return maxDownloadSizeBytes.longValue();
        }
        this.maxDownloadSizeBytes = MAX_DOWNLOAD_SIZE_DEFAULT;

        try {
            this.maxDownloadSizeBytes = Long.parseLong(this.systemService
                    .getProperties()
                    .getProperty(MAX_DOWNLOAD_SIZE_PROPNAME, this.maxDownloadSizeBytes.toString()));
        } catch (final NumberFormatException e) {
            logger.warn(
                    "Error parsing {}, using default of {}", MAX_DOWNLOAD_SIZE_PROPNAME, MAX_DOWNLOAD_SIZE_DEFAULT, e);
        }

        return this.maxDownloadSizeBytes;
    }
}
