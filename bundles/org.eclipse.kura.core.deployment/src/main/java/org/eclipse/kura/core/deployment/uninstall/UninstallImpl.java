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
package org.eclipse.kura.core.deployment.uninstall;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;

import org.eclipse.kura.KuraException;
import org.eclipse.kura.core.deployment.CloudDeploymentHandlerV2;
import org.eclipse.kura.core.deployment.UninstallStatus;
import org.eclipse.kura.core.deployment.install.InstallImpl;
import org.osgi.service.deploymentadmin.DeploymentAdmin;
import org.osgi.service.deploymentadmin.DeploymentPackage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class UninstallImpl {

    private static final Logger logger = LoggerFactory.getLogger(UninstallImpl.class);

    public static final String RESOURCE_UNINSTALL = "uninstall";

    private final CloudDeploymentHandlerV2 callback;
    private final DeploymentAdmin deploymentAdmin;
    private final InstallImpl installImplementation;

    public UninstallImpl(CloudDeploymentHandlerV2 callback, DeploymentAdmin deploymentAdmin,
            InstallImpl installImplementation) {
        this.callback = callback;
        this.deploymentAdmin = deploymentAdmin;
        this.installImplementation = installImplementation;
    }

    private void uninstallCompleteAsync(DeploymentPackageUninstallOptions options, String dpName) {
        KuraUninstallPayload notify = new KuraUninstallPayload(options.getClientId());
        notify.setTimestamp(new Date());
        notify.setUninstallStatus(UninstallStatus.COMPLETED.getStatusString());
        notify.setJobId(options.getJobId());
        notify.setDpName(dpName); // Probably split dpName and dpVersion?
        notify.setUninstallProgress(100);

        this.callback.publishMessage(options, notify, RESOURCE_UNINSTALL);
    }

    public void uninstallFailedAsync(DeploymentPackageUninstallOptions options, String dpName, Exception e) {
        KuraUninstallPayload notify = new KuraUninstallPayload(options.getClientId());
        notify.setTimestamp(new Date());
        notify.setUninstallStatus(UninstallStatus.FAILED.getStatusString());
        notify.setJobId(options.getJobId());
        notify.setDpName(dpName); // Probably split dpName and dpVersion?
        notify.setUninstallProgress(0);
        if (e != null) {
            notify.setErrorMessage(e.getMessage());
        }
        this.callback.publishMessage(options, notify, RESOURCE_UNINSTALL);
    }

    public void uninstaller(DeploymentPackageUninstallOptions options, String packageName) throws KuraException {
        try {
            String name = packageName;
            if (name != null) {
                DeploymentPackage dp = this.deploymentAdmin.getDeploymentPackage(name);
                if (dp != null) {
                    String sUrl = this.installImplementation.getDeployedPackages().getProperty(name);
                    Path archive = Path.of(new URI(sUrl));
                    dp.uninstall();
                    this.installImplementation.removeRegisteredPackage(name, sUrl);
                    if (!Files.deleteIfExists(archive)) {
                        logger.warn("Cannot delete file at URL: {}", sUrl);
                    }
                }
                uninstallCompleteAsync(options, name);

                if (options.isReboot()) {
                    this.callback.rebootAfterDeployment(options.getRebootDelay());
                }
            }
        } catch (Exception e) {
            throw KuraException.internalError(e);
        }
    }

}
