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
package org.eclipse.kura.core.deployment;

import static org.eclipse.kura.cloudconnection.request.RequestHandlerMessageConstants.ARGS_KEY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.kura.KuraErrorCode;
import org.eclipse.kura.KuraException;
import org.eclipse.kura.cloudconnection.message.KuraMessage;
import org.eclipse.kura.cloudconnection.request.RequestHandlerContext;
import org.eclipse.kura.configuration.ConfigurationService;
import org.eclipse.kura.core.deployment.download.DeploymentPackageDownloadOptions;
import org.eclipse.kura.core.deployment.download.DownloadCountingOutputStream;
import org.eclipse.kura.core.deployment.download.impl.DownloadImpl;
import org.eclipse.kura.core.deployment.download.impl.KuraNotifyPayload;
import org.eclipse.kura.core.deployment.hook.DeploymentHookManager;
import org.eclipse.kura.core.deployment.install.DeploymentPackageInstallOptions;
import org.eclipse.kura.core.deployment.install.InstallImpl;
import org.eclipse.kura.core.deployment.install.KuraInstallPayload;
import org.eclipse.kura.core.deployment.uninstall.UninstallImpl;
import org.eclipse.kura.core.inventory.resources.SystemBundle;
import org.eclipse.kura.core.inventory.resources.SystemBundles;
import org.eclipse.kura.core.inventory.resources.SystemDeploymentPackage;
import org.eclipse.kura.core.inventory.resources.SystemDeploymentPackages;
import org.eclipse.kura.core.testutil.TestUtil;
import org.eclipse.kura.data.DataTransportService;
import org.eclipse.kura.deployment.hook.DeploymentHook;
import org.eclipse.kura.deployment.hook.RequestContext;
import org.eclipse.kura.message.KuraRequestPayload;
import org.eclipse.kura.message.KuraResponsePayload;
import org.eclipse.kura.ssl.SslManagerService;
import org.eclipse.kura.system.SystemAdminService;
import org.eclipse.kura.system.SystemService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.BundleException;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.InvalidSyntaxException;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.Version;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.ComponentException;
import org.osgi.service.deploymentadmin.BundleInfo;
import org.osgi.service.deploymentadmin.DeploymentAdmin;
import org.osgi.service.deploymentadmin.DeploymentPackage;

public class CloudDeploymentHandlerV2Test {

    @ParameterizedTest
    @ValueSource(strings = { "download", "install", "uninstall" })
    void rejectsNegativeRequestedRebootDelayBeforeStartingMaintenance(String action) throws Exception {
        CloudDeploymentHandlerV2 handler = activationFixture();
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));
        DataTransportService transport = mock(DataTransportService.class);
        handler.setDataTransportService(transport);
        var payload = new KuraRequestPayload();
        payload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "heater");
        payload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "1.0.0");
        payload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        payload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);
        payload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_URI, "https://example.invalid/heater.dp");
        payload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_PROTOCOL, "HTTPS");
        payload.addMetric(DeploymentPackageOptions.METRIC_DP_REBOOT, true);
        payload.addMetric(DeploymentPackageOptions.METRIC_DP_REBOOT_DELAY, -1);
        var message = new KuraMessage(payload, Map.of(ARGS_KEY.value(), List.of(action)));
        var context = new RequestHandlerContext(null, Map.of());

        KuraException refused = assertThrows(KuraException.class, () -> handler.doExec(context, message));

        assertEquals(KuraErrorCode.BAD_REQUEST, refused.getCode());
        verifyNoInteractions(transport);
    }

    @Test
    void delayedRebootUsesSystemAdministrationWithoutUsingTheExecutor() {
        var handler = new CloudDeploymentHandlerV2();
        SystemAdminService reboot = mock(SystemAdminService.class);
        handler.setSystemAdminService(reboot);

        handler.rebootAfterDeployment(0);

        verify(reboot).reboot();
    }

    @Test
    void interruptedDelayDoesNotSubmitAnyReboot() {
        var handler = new CloudDeploymentHandlerV2();
        SystemAdminService reboot = mock(SystemAdminService.class);
        handler.setSystemAdminService(reboot);
        Thread.currentThread().interrupt();
        try {
            handler.rebootAfterDeployment(0);
            assertTrue(Thread.currentThread().isInterrupted());
            verifyNoInteractions(reboot);
        } finally {
            Thread.interrupted();
        }
    }

    @TempDir
    Path directory;

    private final List<CloudDeploymentHandlerV2> handlers = new ArrayList<>();
    private final Map<String, Object> originalStaticState = new HashMap<>();
    private ExecutorService testExecutor;
    private String originalDpaConfiguration;
    private ComponentContext componentContext;
    private SystemService systemService;
    private Properties systemProperties;

    @BeforeEach
    void isolateState() throws Exception {
        this.originalDpaConfiguration = System.getProperty("dpa.configuration");
        System.setProperty("dpa.configuration", this.directory.resolve("dpa.properties").toString());
        CloudDeploymentHandlerV2 holder = new CloudDeploymentHandlerV2();
        for (String field : List.of("executor", "pendingPackageUrl", "downloadImplementation")) {
            this.originalStaticState.put(field, TestUtil.getFieldValue(holder, field));
            TestUtil.setFieldValue(holder, field, null);
        }
        this.testExecutor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        TestUtil.setFieldValue(holder, "executor", this.testExecutor);
    }

    @AfterEach
    void restoreState() throws Exception {
        try {
            for (CloudDeploymentHandlerV2 handler : this.handlers) {
                handler.deactivate(null);
            }
            this.testExecutor.shutdownNow();
            assertTrue(this.testExecutor.awaitTermination(5, TimeUnit.SECONDS));
        } finally {
            CloudDeploymentHandlerV2 holder = new CloudDeploymentHandlerV2();
            for (Map.Entry<String, Object> original : this.originalStaticState.entrySet()) {
                TestUtil.setFieldValue(holder, original.getKey(), original.getValue());
            }
            if (this.originalDpaConfiguration == null) {
                System.clearProperty("dpa.configuration");
            } else {
                System.setProperty("dpa.configuration", this.originalDpaConfiguration);
            }
        }
    }

    private Map<String, Object> testProperties() {
        return Map.of("downloads.directory", this.directory.toString(),
                "verification.directory", this.directory.resolve("verification").toString());
    }

    private CloudDeploymentHandlerV2 activationFixture() throws Exception {
        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        handler.setDeploymentHookManager(mock(DeploymentHookManager.class));
        this.systemService = mock(SystemService.class);
        this.systemProperties = new Properties();
        this.systemProperties.put("kura.packages", this.directory.resolve("packages").toString());
        this.systemProperties.put("kura.data", this.directory.resolve("data").toString());
        when(this.systemService.getProperties()).thenReturn(this.systemProperties);
        handler.setSystemService(this.systemService);
        BundleContext bundleContext = mock(BundleContext.class);
        when(bundleContext.createFilter(anyString()))
                .thenAnswer(i -> FrameworkUtil.createFilter(i.getArgument(0)));
        this.componentContext = mock(ComponentContext.class);
        when(this.componentContext.getBundleContext()).thenReturn(bundleContext);
        return handler;
    }

    private void awaitTask(CloudDeploymentHandlerV2 handler, String field) throws Exception {
        Future<?> future = (Future<?>) TestUtil.getFieldValue(handler, field);
        assertNotNull(future);
        future.get(2, TimeUnit.SECONDS);
    }


    private static final String COMPONENT_OPTIONS_FIELD = "componentOptions";
    private static final String TEST_XML = "testXml";

    @Test
    public void testActivateNoDeploymentHookManagerException() throws Exception {
        CloudDeploymentHandlerV2 handler = activationFixture();
        handler.unsetDeploymentHookManager(null);
        assertThrows(NullPointerException.class,
                () -> handler.activate(this.componentContext, testProperties()));
        assertNotNull(TestUtil.getFieldValue(handler, "installImplementation"));
    }

    @Test
    public void testActivateNoSystemServiceException() throws Exception {
        CloudDeploymentHandlerV2 handler = activationFixture();
        handler.unsetSystemService(null);
        assertThrows(NullPointerException.class,
                () -> handler.activate(this.componentContext, testProperties()));
    }

    @Test
    public void testActivateNullSystemServicePropertiesException() throws Exception {
        CloudDeploymentHandlerV2 handler = activationFixture();
        when(this.systemService.getProperties()).thenReturn(null);
        Exception failure = assertThrows(NullPointerException.class,
                () -> handler.activate(this.componentContext, testProperties()));
        assertEquals("Properties cannot be null", failure.getMessage());
    }

    @Test
    public void testActivateMissingDpaPathException() throws Exception {
        CloudDeploymentHandlerV2 handler = activationFixture();
        System.clearProperty("dpa.configuration");
        Exception failure = assertThrows(ComponentException.class,
                () -> handler.activate(this.componentContext, testProperties()));
        assertEquals("The value of 'dpa.configuration' is not defined", failure.getMessage());
    }

    @Test
    public void testActivateMissingPackagesPath() throws Exception {
        CloudDeploymentHandlerV2 handler = activationFixture();
        this.systemProperties.remove("kura.packages");
        Exception failure = assertThrows(ComponentException.class,
                () -> handler.activate(this.componentContext, testProperties()));
        assertEquals("The value of 'kura.packages' is not defined", failure.getMessage());
    }

    @Test
    public void testActivateMissingKuraDataDir() throws Exception {
        CloudDeploymentHandlerV2 handler = activationFixture();
        this.systemProperties.remove("kura.data");
        Exception failure = assertThrows(ComponentException.class,
                () -> handler.activate(this.componentContext, testProperties()));
        assertEquals("The value of 'kura.data' is not defined", failure.getMessage());
    }

    @Test
    public void testActivateOk() throws Exception {
        CloudDeploymentHandlerV2 handler = activationFixture();
        handler.activate(this.componentContext, testProperties());
        assertNotNull(TestUtil.getFieldValue(handler, "installImplementation"));
        handler.deactivate(this.componentContext);
        assertNull(TestUtil.getFieldValue(handler, "bundleContext"));
    }

    @Test
    public void testDoGetNoResources() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = Collections.emptyList();
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);
        KuraRequestPayload reqPayload = new KuraRequestPayload();

        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doGet(null, message));
    }

    @Test
    public void testDoGetOtherwise() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("test");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();

        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doGet(null, message));
    }

    @Test
    public void testDoGetDownloadNoPendingRequest() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2();
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("download");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        TestUtil.setFieldValue(deployment, "pendingPackageUrl", null);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(0, resPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_SIZE));
        assertEquals(100, resPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_PROGRESS));
        assertEquals(DownloadStatus.ALREADY_DONE.getStatusString(),
                resPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_STATUS));

    }

    @Test
    public void testDoGetDownloadPendingRequest() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2();
        this.handlers.add(deployment);
        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("download");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        DeploymentPackageDownloadOptions dlOptions = mock(DeploymentPackageDownloadOptions.class);
        TestUtil.setFieldValue(deployment, "downloadOptions", dlOptions);
        TestUtil.setFieldValue(deployment, "pendingPackageUrl", "someValidUrl");

        DownloadImpl dlMock = mock(DownloadImpl.class);
        TestUtil.setFieldValue(deployment, "downloadImplementation", dlMock);

        DownloadCountingOutputStream stream = mock(DownloadCountingOutputStream.class);
        when(dlMock.getDownloadHelper()).thenReturn(stream);

        when(stream.getDownloadTransferStatus()).thenReturn(DownloadStatus.IN_PROGRESS);
        when(stream.getDownloadTransferProgressPercentage()).thenReturn(10L);

        when(dlOptions.getJobId()).thenReturn(1234L);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(0, resPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_SIZE));
        assertEquals(10, resPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_PROGRESS));
        assertEquals(DownloadStatus.IN_PROGRESS.getStatusString(),
                resPayload.getMetric(KuraNotifyPayload.METRIC_TRANSFER_STATUS));
        assertEquals(1234L, resPayload.getMetric(KuraNotifyPayload.METRIC_JOB_ID));

    }

    @Test
    public void testDoGetInstallNoPendingRequest() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2();
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("install");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        InstallImpl ilMock = new InstallImpl(null, null);
        TestUtil.setFieldValue(deployment, "installImplementation", ilMock);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertNotNull(resPayload.getTimestamp());
        assertEquals(InstallStatus.IDLE.getStatusString(),
                resPayload.getMetric(KuraInstallPayload.METRIC_INSTALL_STATUS));
    }

    @Test
    public void testDoGetInstallInProgress() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2();
        this.handlers.add(deployment);
        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("install");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        String dpName = "heater";
        String dpVersion = "1.0.0";
        DeploymentPackageInstallOptions options = new DeploymentPackageInstallOptions(dpName, dpVersion);
        InstallImpl ilMock = new InstallImpl(null, null);
        TestUtil.setFieldValue(deployment, "installImplementation", ilMock);
        TestUtil.setFieldValue(deployment, "activeMaintenance", options);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertNotNull(resPayload.getTimestamp());
        assertEquals(InstallStatus.IN_PROGRESS.getStatusString(),
                resPayload.getMetric(KuraInstallPayload.METRIC_INSTALL_STATUS));
    }

    @Test
    public void testDoGetPackagesEmptyList() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2() {

            @Override
            protected String marshal(Object object) {
                SystemDeploymentPackages packages = (SystemDeploymentPackages) object;
                SystemDeploymentPackage[] packagesArray = packages.getDeploymentPackages();

                assertEquals(0, packagesArray.length);

                return TEST_XML;
            }
        };
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("packages");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        DeploymentAdmin deploymentAdmin = mock(DeploymentAdmin.class);
        DeploymentPackage[] deployedPackages = new DeploymentPackage[0];

        TestUtil.setFieldValue(deployment, "deploymentAdmin", deploymentAdmin);

        when(deploymentAdmin.listDeploymentPackages()).thenReturn(deployedPackages);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(TEST_XML, new String(resPayload.getBody(), Charset.forName("UTF-8")));
    }

    @Test
    public void testDoGetPackagesOneElementListNoBundleInfos() throws KuraException, NoSuchFieldException {
        DeploymentAdmin deploymentAdmin = mock(DeploymentAdmin.class);
        DeploymentPackage[] deployedPackages = new DeploymentPackage[1];
        DeploymentPackage dp = mock(DeploymentPackage.class);
        deployedPackages[0] = dp;

        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2() {

            @Override
            protected String marshal(Object object) {
                SystemDeploymentPackages packages = (SystemDeploymentPackages) object;
                SystemDeploymentPackage[] packagesArray = packages.getDeploymentPackages();

                assertEquals(1, packagesArray.length);
                assertEquals(dp.getName(), packagesArray[0].getName());
                assertEquals(dp.getVersion().toString(), packagesArray[0].getVersion());

                assertEquals(0, packagesArray[0].getBundleInfos().length);

                return TEST_XML;
            }
        };
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("packages");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        TestUtil.setFieldValue(deployment, "deploymentAdmin", deploymentAdmin);

        when(deploymentAdmin.listDeploymentPackages()).thenReturn(deployedPackages);
        when(dp.getName()).thenReturn("heater");
        when(dp.getVersion()).thenReturn(new Version("1.0.0"));
        when(dp.getBundleInfos()).thenReturn(new BundleInfo[0]);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(TEST_XML, new String(resPayload.getBody(), Charset.forName("UTF-8")));
    }

    @Test
    public void testDoGetPackagesOneElementList() throws KuraException, NoSuchFieldException {
        DeploymentAdmin deploymentAdmin = mock(DeploymentAdmin.class);
        DeploymentPackage[] deployedPackages = new DeploymentPackage[1];
        DeploymentPackage dp = mock(DeploymentPackage.class);
        deployedPackages[0] = dp;

        BundleInfo[] bundleInfos = new BundleInfo[1];
        BundleInfo bundleInfo = mock(BundleInfo.class);
        bundleInfos[0] = bundleInfo;

        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2() {

            @Override
            protected String marshal(Object object) {
                SystemDeploymentPackages packages = (SystemDeploymentPackages) object;
                SystemDeploymentPackage[] packagesArray = packages.getDeploymentPackages();

                assertEquals(1, packagesArray.length);
                assertEquals(dp.getName(), packagesArray[0].getName());
                assertEquals(dp.getVersion().toString(), packagesArray[0].getVersion());

                SystemBundle[] bis = packagesArray[0].getBundleInfos();
                assertEquals(1, bis.length);
                assertEquals(bundleInfo.getSymbolicName(), bis[0].getName());
                assertEquals(bundleInfo.getVersion().toString(), bis[0].getVersion());

                return TEST_XML;
            }
        };
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("packages");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        TestUtil.setFieldValue(deployment, "deploymentAdmin", deploymentAdmin);

        when(deploymentAdmin.listDeploymentPackages()).thenReturn(deployedPackages);
        when(dp.getName()).thenReturn("heater");
        when(dp.getVersion()).thenReturn(new Version("1.0.0"));
        when(dp.getBundleInfos()).thenReturn(bundleInfos);
        when(bundleInfo.getSymbolicName()).thenReturn("org.eclipse.kura.demo.heater");
        when(bundleInfo.getVersion()).thenReturn(new Version("1.0.0"));

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(TEST_XML, new String(resPayload.getBody(), Charset.forName("UTF-8")));
    }

    @Test
    public void testDoGetBundlesNoBundleInstalled() throws KuraException, NoSuchFieldException {
        String xml = TEST_XML;

        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2() {

            @Override
            protected String marshal(Object object) {
                SystemBundles bundles = (SystemBundles) object;
                SystemBundle[] bundleArray = bundles.getBundles();
                assertEquals(0, bundleArray.length);

                return xml;
            }
        };
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("bundles");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        BundleContext context = mock(BundleContext.class);
        TestUtil.setFieldValue(deployment, "bundleContext", context);

        when(context.getBundles()).thenReturn(new Bundle[0]);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(xml, new String(resPayload.getBody(), Charset.forName("UTF-8")));
    }

    @Test
    public void testDoGetBundlesBundleUninstalled() throws KuraException, NoSuchFieldException {
        Bundle[] bundles = new Bundle[1];
        Bundle bundle = mock(Bundle.class);
        bundles[0] = bundle;

        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2() {

            @Override
            protected String marshal(Object object) {
                SystemBundles bundles = (SystemBundles) object;
                SystemBundle[] bundleArray = bundles.getBundles();
                assertEquals(1, bundleArray.length);

                assertEquals(bundle.getSymbolicName(), bundleArray[0].getName());
                assertEquals(bundle.getVersion().toString(), bundleArray[0].getVersion());
                assertEquals(bundle.getBundleId(), bundleArray[0].getId());
                assertEquals("UNINSTALLED", bundleArray[0].getState());

                return TEST_XML;
            }
        };
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("bundles");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        BundleContext context = mock(BundleContext.class);
        TestUtil.setFieldValue(deployment, "bundleContext", context);

        when(context.getBundles()).thenReturn(bundles);
        when(bundle.getSymbolicName()).thenReturn("org.eclipse.kura.demo.heater");
        when(bundle.getVersion()).thenReturn(new Version("1.0.0"));
        when(bundle.getBundleId()).thenReturn(1L);
        when(bundle.getState()).thenReturn(Bundle.UNINSTALLED);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(TEST_XML, new String(resPayload.getBody(), Charset.forName("UTF-8")));
    }

    @Test
    public void testDoGetBundlesBundleInstalled() throws KuraException, NoSuchFieldException {
        Bundle[] bundles = new Bundle[1];
        Bundle bundle = mock(Bundle.class);
        bundles[0] = bundle;

        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2() {

            @Override
            protected String marshal(Object object) {
                SystemBundles bundles = (SystemBundles) object;
                SystemBundle[] bundleArray = bundles.getBundles();
                assertEquals(1, bundleArray.length);

                assertEquals(bundle.getSymbolicName(), bundleArray[0].getName());
                assertEquals(bundle.getVersion().toString(), bundleArray[0].getVersion());
                assertEquals(bundle.getBundleId(), bundleArray[0].getId());
                assertEquals("INSTALLED", bundleArray[0].getState());

                return TEST_XML;
            }
        };
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("bundles");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        BundleContext context = mock(BundleContext.class);
        TestUtil.setFieldValue(deployment, "bundleContext", context);

        when(context.getBundles()).thenReturn(bundles);
        when(bundle.getSymbolicName()).thenReturn("org.eclipse.kura.demo.heater");
        when(bundle.getVersion()).thenReturn(new Version("1.0.0"));
        when(bundle.getBundleId()).thenReturn(1L);
        when(bundle.getState()).thenReturn(Bundle.INSTALLED);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(TEST_XML, new String(resPayload.getBody(), Charset.forName("UTF-8")));
    }

    @Test
    public void testDoGetBundlesBundleResolved() throws KuraException, NoSuchFieldException {
        Bundle[] bundles = new Bundle[1];
        Bundle bundle = mock(Bundle.class);
        bundles[0] = bundle;

        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2() {

            @Override
            protected String marshal(Object object) {
                SystemBundles bundles = (SystemBundles) object;
                SystemBundle[] bundleArray = bundles.getBundles();
                assertEquals(1, bundleArray.length);

                assertEquals(bundle.getSymbolicName(), bundleArray[0].getName());
                assertEquals(bundle.getVersion().toString(), bundleArray[0].getVersion());
                assertEquals(bundle.getBundleId(), bundleArray[0].getId());
                assertEquals("RESOLVED", bundleArray[0].getState());

                return TEST_XML;
            }
        };
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("bundles");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        BundleContext context = mock(BundleContext.class);
        TestUtil.setFieldValue(deployment, "bundleContext", context);

        when(context.getBundles()).thenReturn(bundles);
        when(bundle.getSymbolicName()).thenReturn("org.eclipse.kura.demo.heater");
        when(bundle.getVersion()).thenReturn(new Version("1.0.0"));
        when(bundle.getBundleId()).thenReturn(1L);
        when(bundle.getState()).thenReturn(Bundle.RESOLVED);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(TEST_XML, new String(resPayload.getBody(), Charset.forName("UTF-8")));
    }

    @Test
    public void testDoGetBundlesBundleStarting() throws KuraException, NoSuchFieldException {
        Bundle[] bundles = new Bundle[1];
        Bundle bundle = mock(Bundle.class);
        bundles[0] = bundle;

        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2() {

            @Override
            protected String marshal(Object object) {
                SystemBundles bundles = (SystemBundles) object;
                SystemBundle[] bundleArray = bundles.getBundles();
                assertEquals(1, bundleArray.length);

                assertEquals(bundle.getSymbolicName(), bundleArray[0].getName());
                assertEquals(bundle.getVersion().toString(), bundleArray[0].getVersion());
                assertEquals(bundle.getBundleId(), bundleArray[0].getId());
                assertEquals("STARTING", bundleArray[0].getState());

                return TEST_XML;
            }
        };
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("bundles");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        BundleContext context = mock(BundleContext.class);
        TestUtil.setFieldValue(deployment, "bundleContext", context);

        when(context.getBundles()).thenReturn(bundles);
        when(bundle.getSymbolicName()).thenReturn("org.eclipse.kura.demo.heater");
        when(bundle.getVersion()).thenReturn(new Version("1.0.0"));
        when(bundle.getBundleId()).thenReturn(1L);
        when(bundle.getState()).thenReturn(Bundle.STARTING);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(TEST_XML, new String(resPayload.getBody(), Charset.forName("UTF-8")));
    }

    @Test
    public void testDoGetBundlesBundleStopping() throws KuraException, NoSuchFieldException {
        Bundle[] bundles = new Bundle[1];
        Bundle bundle = mock(Bundle.class);
        bundles[0] = bundle;

        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2() {

            @Override
            protected String marshal(Object object) {
                SystemBundles bundles = (SystemBundles) object;
                SystemBundle[] bundleArray = bundles.getBundles();
                assertEquals(1, bundleArray.length);

                assertEquals(bundle.getSymbolicName(), bundleArray[0].getName());
                assertEquals(bundle.getVersion().toString(), bundleArray[0].getVersion());
                assertEquals(bundle.getBundleId(), bundleArray[0].getId());
                assertEquals("STOPPING", bundleArray[0].getState());

                return TEST_XML;
            }
        };
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("bundles");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        BundleContext context = mock(BundleContext.class);
        TestUtil.setFieldValue(deployment, "bundleContext", context);

        when(context.getBundles()).thenReturn(bundles);
        when(bundle.getSymbolicName()).thenReturn("org.eclipse.kura.demo.heater");
        when(bundle.getVersion()).thenReturn(new Version("1.0.0"));
        when(bundle.getBundleId()).thenReturn(1L);
        when(bundle.getState()).thenReturn(Bundle.STOPPING);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(TEST_XML, new String(resPayload.getBody(), Charset.forName("UTF-8")));
    }

    @Test
    public void testDoGetBundlesBundleActive() throws KuraException, NoSuchFieldException {
        Bundle[] bundles = new Bundle[1];
        Bundle bundle = mock(Bundle.class);
        bundles[0] = bundle;

        CloudDeploymentHandlerV2 deployment = new CloudDeploymentHandlerV2() {

            @Override
            protected String marshal(Object object) {
                SystemBundles bundles = (SystemBundles) object;
                SystemBundle[] bundleArray = bundles.getBundles();
                assertEquals(1, bundleArray.length);

                assertEquals(bundle.getSymbolicName(), bundleArray[0].getName());
                assertEquals(bundle.getVersion().toString(), bundleArray[0].getVersion());
                assertEquals(bundle.getBundleId(), bundleArray[0].getId());
                assertEquals("ACTIVE", bundleArray[0].getState());

                return TEST_XML;
            }
        };
        this.handlers.add(deployment);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("bundles");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload request = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(request, reqResources);

        BundleContext context = mock(BundleContext.class);
        TestUtil.setFieldValue(deployment, "bundleContext", context);

        when(context.getBundles()).thenReturn(bundles);
        when(bundle.getSymbolicName()).thenReturn("org.eclipse.kura.demo.heater");
        when(bundle.getVersion()).thenReturn(new Version("1.0.0"));
        when(bundle.getBundleId()).thenReturn(1L);
        when(bundle.getState()).thenReturn(Bundle.ACTIVE);

        KuraMessage resMessage = deployment.doGet(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        assertEquals(TEST_XML, new String(resPayload.getBody(), Charset.forName("UTF-8")));
    }

    @Test
    public void testDoDelNoResources() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = Collections.emptyList();
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doDel(null, message));
    }

    @Test
    public void testDoDelOtherwise() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("test");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doDel(null, message));
    }

    @Test
    public void testDoDelNormal() throws Exception {
        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        DownloadImpl dlMock = mock(DownloadImpl.class);
        TestUtil.setFieldValue(handler, "downloadImplementation", dlMock);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_DOWNLOAD);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        DownloadCountingOutputStream stream = mock(DownloadCountingOutputStream.class);
        when(dlMock.getDownloadHelper()).thenReturn(stream);

        when(dlMock.deleteDownloadedFile()).thenReturn(true);

        handler.doDel(null, message);

        verify(dlMock).getDownloadHelper();
        verify(dlMock).deleteDownloadedFile();
        verify(stream).cancelDownload();
    }

    @Test
    public void testDoDelException() throws Exception {
        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        DownloadImpl dlMock = mock(DownloadImpl.class);
        String mesg = "test";
        when(dlMock.getDownloadHelper()).thenThrow(new RuntimeException(mesg));
        TestUtil.setFieldValue(handler, "downloadImplementation", dlMock);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_DOWNLOAD);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doDel(null, message));

        verify(dlMock).getDownloadHelper();
    }

    @Test
    public void testDoExecNoResources() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = Collections.emptyList();
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecOtherwise() throws KuraException, NoSuchFieldException {
        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add("test");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecInstallDeploymentOptionsException() throws KuraException, NoSuchFieldException {
        // fail immediately after calling doExecInstall

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_INSTALL);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecInstallPendingPackage() throws KuraException, NoSuchFieldException {
        // fail at pending test

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_INSTALL);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        DownloadImpl dlMock = mock(DownloadImpl.class);
        KuraException ex = new KuraException(KuraErrorCode.OPERATION_NOT_SUPPORTED);
        when(dlMock.isAlreadyDownloaded()).thenThrow(ex);
        TestUtil.setFieldValue(handler, "downloadImplementation", dlMock);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecInstallNotDownloaded() throws KuraException, NoSuchFieldException {
        // fail because not downloaded

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_INSTALL);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);
        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        DownloadImpl dlMock = mock(DownloadImpl.class);
        when(dlMock.isAlreadyDownloaded()).thenReturn(false);
        TestUtil.setFieldValue(handler, "downloadImplementation", dlMock);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecInstallDownloadedExceptionInstalling() throws KuraException, NoSuchFieldException {
        // fail without file

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2() {

            @Override
            protected File getDpDownloadFile(DeploymentPackageInstallOptions options) throws IOException {
                throw new IOException("test");
            }
        };
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_INSTALL);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);
        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        DownloadImpl dlMock = mock(DownloadImpl.class);
        when(dlMock.isAlreadyDownloaded()).thenReturn(true);
        TestUtil.setFieldValue(handler, "downloadImplementation", dlMock);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecInstallDownloaded() throws Exception {

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        Files.writeString(this.directory.resolve("heater_1.0.0.dp"), "downloaded package fixture");
        this.handlers.add(handler);

        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        DeploymentHookManager dhmMock = mock(DeploymentHookManager.class);
        handler.setDeploymentHookManager(dhmMock);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_INSTALL);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);
        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "heater");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "1.0.0");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        DownloadImpl dlMock = mock(DownloadImpl.class);
        when(dlMock.isAlreadyDownloaded()).thenReturn(true);
        TestUtil.setFieldValue(handler, "downloadImplementation", dlMock);

        InstallImpl installImpl = mock(InstallImpl.class);
        when(installImpl.priorInstall(any())).thenReturn(org.eclipse.kura.internal.deployment.registry.CloudDeploymentReceipt.Outcome.ABSENT);
        TestUtil.setFieldValue(handler, "installImplementation", installImpl);

        RequestHandlerContext requestContext = new RequestHandlerContext(null, Collections.emptyMap());
        KuraMessage resMessage = handler.doExec(requestContext, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode(), "Response code should match expected");

        awaitTask(handler, "installerFuture");
        verify(installImpl).installDpAndReport(any(), any());
        assertNull(TestUtil.getFieldValue(handler, "activeMaintenance"));
    }

    @Test
    public void testDoExecDownloadOptionsException() throws KuraException, NoSuchFieldException {
        // fail soon after calling doExecDownload

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_DOWNLOAD);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);
        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecDownloadPendingUrl() throws KuraException, NoSuchFieldException {
        // fail at pending url

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_DOWNLOAD);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_URI, "");
        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_PROTOCOL, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        when(dtsMock.getClientId()).thenReturn("ClientId");

        TestUtil.setFieldValue(handler, "pendingPackageUrl", "url");

        KuraMessage resMessage = handler.doExec(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        TestUtil.setFieldValue(handler, "pendingPackageUrl", null);

        assertEquals(KuraResponsePayload.RESPONSE_CODE_ERROR, resPayload.getResponseCode(), "Response code should match expected");
        assertNotNull(resPayload.getTimestamp(), "Response timestamp should be set");
        assertEquals("Another resource is already in download", new String(resPayload.getBody(), Charset.forName("UTF-8")), "Body should match");
        assertEquals(DownloadStatus.IN_PROGRESS.getStatusString(),
                resPayload.getMetric(CloudDeploymentHandlerV2.METRIC_DOWNLOAD_STATUS));
    }

    @Test
    public void testDoExecDownloadIsDownloadedException() throws KuraException, NoSuchFieldException {
        // fail with DownloadImpl exception

        DownloadImpl dlMock = mock(DownloadImpl.class);

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2() {

            @Override
            protected DownloadImpl createDownloadImpl(DeploymentPackageDownloadOptions options) {
                return dlMock;
            }
        };
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_DOWNLOAD);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_URI, "");
        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_PROTOCOL, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        when(dtsMock.getClientId()).thenReturn("ClientId");

        Exception ex = new KuraException(KuraErrorCode.NOT_CONNECTED);
        when(dlMock.isAlreadyDownloaded()).thenThrow(ex);

        KuraMessage resMessage = handler.doExec(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_ERROR, resPayload.getResponseCode(), "Response code should match expected");
        assertNotNull(resPayload.getTimestamp(), "Response timestamp should be set");
        assertEquals("Error checking download status", new String(resPayload.getBody(), Charset.forName("UTF-8")), "Body should match");

        verify(dlMock).isAlreadyDownloaded();
    }

    @Test
    public void testDoExecDownloadDownloaderException() throws KuraException, NoSuchFieldException {
        // fail soon after calling doExecDownload

        DownloadImpl dlMock = mock(DownloadImpl.class);

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2() {

            @Override
            protected DownloadImpl createDownloadImpl(DeploymentPackageDownloadOptions options) {
                return dlMock;
            }
        };
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_DOWNLOAD);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_URI, "");
        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_PROTOCOL, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        when(dtsMock.getClientId()).thenReturn("ClientId");

        when(dlMock.isAlreadyDownloaded()).thenReturn(true);

        doThrow(new RuntimeException("test")).when(dlMock).setSslManager(null);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));

        verify(dlMock).isAlreadyDownloaded();
        verify(dlMock).setSslManager(null);
    }

    @Test
    public void testDoExecDownloadSuccessfulNoInstall() throws Exception {
        DownloadImpl dlMock = mock(DownloadImpl.class);

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2() {

            @Override
            protected DownloadImpl createDownloadImpl(DeploymentPackageDownloadOptions options) {
                return dlMock;
            }
        };
        this.handlers.add(handler);
        SystemService system = mock(SystemService.class);
        when(system.getProperties()).thenReturn(new Properties());
        handler.setSystemService(system);

        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        DeploymentHookManager dhmMock = mock(DeploymentHookManager.class);
        handler.setDeploymentHookManager(dhmMock);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_DOWNLOAD);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_URI,
                "https://s3-us-west-2.amazonaws.com/kura-repo/drivers/3.0.0-RELEASE/org.eclipse.kura.demo.heater_1.0.100.dp");
        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_PROTOCOL, "http");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "heater");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "1.0.0");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);
        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_INSTALL, false);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        SslManagerService sslManagerService = mock(SslManagerService.class);
        handler.setSslManagerService(sslManagerService);

        when(dlMock.isAlreadyDownloaded()).thenReturn(false);
        when(dtsMock.getClientId()).thenReturn("ClientId");
        TestUtil.setFieldValue(handler, "pendingPackageUrl", null);

        RequestHandlerContext requestContext = new RequestHandlerContext(null, Collections.emptyMap());
        KuraMessage resMessage = handler.doExec(requestContext, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());
        awaitTask(handler, "downloaderFuture");
        verify(dlMock).downloadDeploymentPackageInternal();
        assertNull(TestUtil.getFieldValue(handler, "pendingPackageUrl"));
    }

    @Test
    public void testDoExecDownloadFailure()
            throws Exception {
        DownloadImpl dlMock = mock(DownloadImpl.class);

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2() {

            @Override
            protected DownloadImpl createDownloadImpl(DeploymentPackageDownloadOptions options) {
                return dlMock;
            }
        };
        this.handlers.add(handler);
        SystemService system = mock(SystemService.class);
        when(system.getProperties()).thenReturn(new Properties());
        handler.setSystemService(system);

        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        DeploymentHookManager dhmMock = mock(DeploymentHookManager.class);
        handler.setDeploymentHookManager(dhmMock);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_DOWNLOAD);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_URI, "http://heater.value");
        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_PROTOCOL, "http");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "heater");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "1.0.0");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        SslManagerService sslManagerService = mock(SslManagerService.class);
        handler.setSslManagerService(sslManagerService);

        when(dtsMock.getClientId()).thenReturn("ClientId");

        when(dlMock.isAlreadyDownloaded()).thenReturn(false);
        doThrow(new KuraException(KuraErrorCode.INTERNAL_ERROR)).when(dlMock).downloadDeploymentPackageInternal();

        RequestHandlerContext requestContext = new RequestHandlerContext(null, Collections.emptyMap());
        KuraMessage resMessage = handler.doExec(requestContext, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode());

        awaitTask(handler, "downloaderFuture");
        verify(dlMock).downloadDeploymentPackageInternal();
        assertNull(TestUtil.getFieldValue(handler, "pendingPackageUrl"));
    }

    private KuraMessage maintenanceRequest(String action, String name, long job) {
        var payload = new KuraRequestPayload();
        payload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, name);
        payload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "1.0.0");
        payload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, job);
        payload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);
        return new KuraMessage(payload, Map.of(ARGS_KEY.value(), List.of(action)));
    }

    @Test
    void queuedInstallRetainsItsOriginalJobAndRejectsOtherMaintenance() throws Exception {
        Path input = Files.createFile(this.directory.resolve("original.dp"));
        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2() {
            @Override
            protected File getDpDownloadFile(DeploymentPackageInstallOptions options) {
                return input.toFile();
            }
        };
        this.handlers.add(handler);
        handler.setDataTransportService(mock(DataTransportService.class));
        handler.setDeploymentHookManager(mock(DeploymentHookManager.class));
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));
        var installer = mock(InstallImpl.class);
        when(installer.priorInstall(any())).thenReturn(org.eclipse.kura.internal.deployment.registry.CloudDeploymentReceipt.Outcome.ABSENT);
        TestUtil.setFieldValue(handler, "installImplementation", installer);
        var context = new RequestHandlerContext(null, Collections.emptyMap());
        var queued = new CountDownLatch(1);
        this.testExecutor.submit(() -> queued.await(5, TimeUnit.SECONDS));
        try {
            handler.doExec(context, maintenanceRequest("install", "first", 501));
            assertThrows(KuraException.class, () -> handler.doExec(context, maintenanceRequest("install", "second", 502)));
            assertThrows(KuraException.class, () -> handler.doExec(context, maintenanceRequest("uninstall", "first", 503)));
            verify(installer).priorInstall(org.mockito.ArgumentMatchers.argThat(o -> o.getJobId() == 501L));
            org.mockito.Mockito.verifyNoMoreInteractions(installer);
            var download = new DeploymentPackageInstallOptions("download", "1.0.0");
            handler.installDownloadedFile(input.toFile(), download);
            verify(installer).installFailedAsync(eq(download), eq("original.dp"), any(KuraException.class));
            verify(installer, never()).installDpAndReport(any(), any());
        } finally {
            queued.countDown();
        }
        awaitTask(handler, "installerFuture");
        var accepted = org.mockito.ArgumentCaptor.forClass(DeploymentPackageInstallOptions.class);
        verify(installer).installDpAndReport(accepted.capture(), eq(input.toFile()));
        assertEquals(501L, accepted.getValue().getJobId());
        assertEquals("first", accepted.getValue().getDpName());
    }

    @Test
    void uninstallHoldsAdmissionUntilItsOwnWorkerExits() throws Exception {
        var worker = mock(UninstallImpl.class);
        var handler = new CloudDeploymentHandlerV2() {
            @Override
            protected UninstallImpl createUninstallImpl() {
                return worker;
            }
        };
        this.handlers.add(handler);
        handler.setDataTransportService(mock(DataTransportService.class));
        var context = new RequestHandlerContext(null, Collections.emptyMap());
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return null;
        }).when(worker).uninstaller(any(), eq("first"));
        handler.doExec(context, maintenanceRequest("uninstall", "first", 101));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertThrows(KuraException.class, () -> handler.doExec(context, maintenanceRequest("uninstall", "second", 102)));
        } finally {
            finish.countDown();
        }
        awaitTask(handler, "installerFuture");
        verify(worker, never()).uninstaller(any(), eq("second"));
        handler.doExec(context, maintenanceRequest("uninstall", "next", 103));
        awaitTask(handler, "installerFuture");
        verify(worker).uninstaller(any(), eq("next"));
    }

    @Test
    void deactivationCancelsQueuedUninstallBeforeDispatch() throws Exception {
        var worker = mock(UninstallImpl.class);
        var handler = new CloudDeploymentHandlerV2() {
            @Override
            protected UninstallImpl createUninstallImpl() {
                return worker;
            }
        };
        this.handlers.add(handler);
        handler.setDataTransportService(mock(DataTransportService.class));
        var context = new RequestHandlerContext(null, Collections.emptyMap());
        var release = new CountDownLatch(1);
        this.testExecutor.submit(() -> release.await(5, TimeUnit.SECONDS));
        try {
            handler.doExec(context, maintenanceRequest("uninstall", "cancelled", 601));
            handler.deactivate(null);
            assertThrows(KuraException.class, () -> handler.doExec(context, maintenanceRequest("uninstall", "late", 602)));
        } finally {
            release.countDown();
        }
        this.testExecutor.submit(() -> {}).get(2, TimeUnit.SECONDS);
        verifyNoInteractions(worker);
        assertNull(TestUtil.getFieldValue(handler, "activeMaintenance"));
    }

    @Test
    public void testDoExecUninstallOptionsException() throws KuraException, NoSuchFieldException {
        // fail soon after calling doExecUninstall

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_UNINSTALL);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecUninstallPendingUrl() throws KuraException, NoSuchFieldException {
        // fail at installing/pending package name

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_UNINSTALL);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        when(dtsMock.getClientId()).thenReturn("ClientId");

        TestUtil.setFieldValue(handler, "activeMaintenance", new DeploymentPackageInstallOptions("active", "1.0.0"));

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecUninstallIsDownloadedException() throws KuraException, NoSuchFieldException {
        // fail with UninstallImpl exception
        String testMesg = "testMesg";

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2() {

            @Override
            protected UninstallImpl createUninstallImpl() {
                throw new RuntimeException(testMesg);
            }
        };
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_UNINSTALL);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_URI, "");
        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_PROTOCOL, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);

        DataTransportService dtsMock = mock(DataTransportService.class);
        handler.setDataTransportService(dtsMock);

        when(dtsMock.getClientId()).thenReturn("ClientId");


        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecStopNoBundleId() throws KuraException, NoSuchFieldException {
        // don't fail before the actual call

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_STOP);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecStartNoBundleId() throws KuraException, NoSuchFieldException {
        // fail because of missing/null bundle id

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_START);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecStartNFE() throws KuraException, NoSuchFieldException {
        // fail because of String bundle id

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_START);
        resourcesList.add("aa");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecStartNullBundle() throws KuraException, NoSuchFieldException {
        // fail because of null bundle

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_START);
        resourcesList.add("99");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        BundleContext ctxMock = mock(BundleContext.class);
        TestUtil.setFieldValue(handler, "bundleContext", ctxMock);

        when(ctxMock.getBundle(99)).thenReturn(null);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));

        verify(ctxMock).getBundle(99);
    }

    @Test
    public void testDoExecStartBundleExc() throws KuraException, NoSuchFieldException, BundleException {
        // fail because of start exception

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_START);
        resourcesList.add("99");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        BundleContext ctxMock = mock(BundleContext.class);
        TestUtil.setFieldValue(handler, "bundleContext", ctxMock);

        Bundle bundleMock = mock(Bundle.class);
        when(ctxMock.getBundle(99)).thenReturn(bundleMock);

        BundleException ex = new BundleException("test");
        doThrow(ex).when(bundleMock).start();

        assertThrows(KuraException.class, () -> handler.doExec(null, message));

        verify(ctxMock).getBundle(99);
        verify(bundleMock).start();
    }

    @Test
    public void testDoExecStopBundle() throws KuraException, NoSuchFieldException, BundleException {
        // OK

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_STOP);
        resourcesList.add("99");
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();
        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        BundleContext ctxMock = mock(BundleContext.class);
        TestUtil.setFieldValue(handler, "bundleContext", ctxMock);

        Bundle bundleMock = mock(Bundle.class);
        when(ctxMock.getBundle(99)).thenReturn(bundleMock);

        KuraMessage resMessage = handler.doExec(null, message);

        KuraResponsePayload resPayload = (KuraResponsePayload) resMessage.getPayload();

        assertEquals(KuraResponsePayload.RESPONSE_CODE_OK, resPayload.getResponseCode(), "Response code should match expected");

        verify(ctxMock).getBundle(99);
        verify(bundleMock).stop();
    }

    private ServiceReference<DeploymentHook> mockHookReference(String kuraServicePid, DeploymentHook deploymentHook) {
        @SuppressWarnings("unchecked")
        final ServiceReference<DeploymentHook> reference = mock(ServiceReference.class);
        when(reference.getProperty(anyString())).then(invocation -> {
            String arg = invocation.getArgument(0, String.class);
            if (ConfigurationService.KURA_SERVICE_PID.equals(arg)) {
                return kuraServicePid;
            }
            return deploymentHook;
        });
        return reference;
    }

    private DeploymentHookManager getDeploymentHookManager() throws NoSuchFieldException {
        final DeploymentHookManager result = new DeploymentHookManager();
        final BundleContext mockBundleContext = mock(BundleContext.class);
        when(mockBundleContext.getService(any())).then(invocation -> {
            final ServiceReference<?> ref = invocation.getArgument(0, ServiceReference.class);
            return ref.getProperty("service");
        });
        TestUtil.setFieldValue(result, "bundleContext", mockBundleContext);
        return result;
    }

    @Test
    public void testDoExecDownloadNoRegisteredHookException() throws KuraException, NoSuchFieldException {

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        final DeploymentHookManager manager = getDeploymentHookManager();
        handler.setDeploymentHookManager(manager);
        handler.setDataTransportService(mock(DataTransportService.class));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_DOWNLOAD);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);
        KuraRequestPayload reqPayload = new KuraRequestPayload();

        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_URI, "http://localhost:1234");
        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_PROTOCOL, "HTTP");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "test");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "1.0");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_REQUEST_TYPE, "someRequestType");

        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecInstallNoRegisteredHookException() throws KuraException, NoSuchFieldException {

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        final DeploymentHookManager manager = getDeploymentHookManager();
        handler.setDeploymentHookManager(manager);
        handler.setDataTransportService(mock(DataTransportService.class));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_INSTALL);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);
        KuraRequestPayload reqPayload = new KuraRequestPayload();

        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "test");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "1.0");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, false);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_REQUEST_TYPE, "someRequestType");

        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
    }

    @Test
    public void testDoExecDownloadShouldAbortOnPreDownload() throws KuraException, NoSuchFieldException {
        AtomicBoolean hookCalled = new AtomicBoolean();

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, "installVerificationDir", this.directory.toString());
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        final DeploymentHookManager manager = getDeploymentHookManager();
        manager.bindHook(mockHookReference("testHook", new DeploymentHook() {

            @Override
            public void preDownload(RequestContext context, Map<String, Object> properties) throws KuraException {
                hookCalled.set(true);
                throw new IllegalStateException("Aborted by hook");
            }

            @Override
            public void postInstall(RequestContext context, Map<String, Object> properties) throws KuraException {
            }

            @Override
            public void postDownload(RequestContext context, Map<String, Object> properties) throws KuraException {
            }
        }));
        final Properties associations = new Properties();
        associations.setProperty("testRequest", "testHook");
        manager.updateAssociations(associations);

        handler.setDeploymentHookManager(manager);
        handler.setDataTransportService(mock(DataTransportService.class));

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_DOWNLOAD);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();

        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_URI, "");
        reqPayload.addMetric(DeploymentPackageDownloadOptions.METRIC_DP_DOWNLOAD_PROTOCOL, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1234L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, true);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_REQUEST_TYPE, "testRequest");

        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
        assertTrue(hookCalled.get());
    }

    @Test
    public void testDoExecInstallShouldAbortOnPostDownload() throws Exception {
        AtomicBoolean hookCalled = new AtomicBoolean();
        Files.writeString(this.directory.resolve("test-1.0.sh"), "downloaded script fixture");

        CloudDeploymentHandlerV2 handler = new CloudDeploymentHandlerV2();
        this.handlers.add(handler);
        TestUtil.setFieldValue(handler, "installImplementation", mock(InstallImpl.class));
        TestUtil.setFieldValue(handler, COMPONENT_OPTIONS_FIELD, new CloudDeploymentHandlerV2Options(testProperties()));

        final DeploymentHookManager manager = getDeploymentHookManager();
        manager.bindHook(mockHookReference("testHook", new DeploymentHook() {

            @Override
            public void preDownload(RequestContext context, Map<String, Object> properties) throws KuraException {
            }

            @Override
            public void postInstall(RequestContext context, Map<String, Object> properties) throws KuraException {
            }

            @Override
            public void postDownload(RequestContext context, Map<String, Object> properties) throws KuraException {
                hookCalled.set(true);
                throw new IllegalStateException("Aborted by hook");
            }
        }));
        final Properties associations = new Properties();
        associations.setProperty("testRequest", "testHook");
        manager.updateAssociations(associations);
        assertTrue(manager.getHook("testRequest") != null);

        handler.setDeploymentHookManager(manager);
        handler.setDataTransportService(mock(DataTransportService.class));
        final DownloadImpl mockDownloadImpl = mock(DownloadImpl.class);
        when(mockDownloadImpl.isAlreadyDownloaded()).thenReturn(true);
        TestUtil.setFieldValue(handler, "downloadImplementation", mockDownloadImpl);

        List<String> resourcesList = new ArrayList<>();
        resourcesList.add(CloudDeploymentHandlerV2.RESOURCE_INSTALL);
        Map<String, Object> reqResources = new HashMap<>();
        reqResources.put(ARGS_KEY.value(), resourcesList);

        KuraRequestPayload reqPayload = new KuraRequestPayload();

        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_NAME, "test");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_DP_VERSION, "1.0");
        reqPayload.addMetric(DeploymentPackageOptions.METRIC_JOB_ID, 1237L);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_DP_INSTALL_SYSTEM_UPDATE, true);
        reqPayload.addMetric(DeploymentPackageInstallOptions.METRIC_REQUEST_TYPE, "testRequest");

        KuraMessage message = new KuraMessage(reqPayload, reqResources);

        assertThrows(KuraException.class, () -> handler.doExec(null, message));
        assertTrue(hookCalled.get());
    }

}
