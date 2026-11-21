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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Date;

import org.eclipse.kura.KuraException;
import org.eclipse.kura.core.deployment.CloudDeploymentHandlerV2;
import org.eclipse.kura.core.deployment.UninstallStatus;
import org.eclipse.kura.core.deployment.install.InstallImpl;
import org.eclipse.kura.internal.deployment.registry.CloudUninstallReceipt;
import org.eclipse.kura.internal.deployment.registry.CloudUninstallReceipt.Outcome;
import org.osgi.service.deploymentadmin.DeploymentAdmin;
import org.osgi.service.deploymentadmin.DeploymentPackage;

public class UninstallImpl {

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

    private void notifyOutcome(DeploymentPackageUninstallOptions options, String name, UninstallStatus status,
            Exception failure) {
        KuraUninstallPayload notify = new KuraUninstallPayload(options.getClientId());
        notify.setTimestamp(new Date());
        notify.setUninstallStatus(status.getStatusString());
        notify.setJobId(options.getJobId());
        notify.setDpName(name);
        notify.setUninstallProgress(status == UninstallStatus.COMPLETED ? 100 : 0);
        if (failure != null) {
            notify.setErrorMessage(failure.getMessage());
        }
        this.callback.publishMessage(options, notify, RESOURCE_UNINSTALL);
    }

    public void uninstallFailedAsync(DeploymentPackageUninstallOptions options, String name, Exception failure) {
        notifyOutcome(options, name, UninstallStatus.FAILED, failure);
    }

    public void uninstaller(DeploymentPackageUninstallOptions options, String packageName) throws KuraException {
        if (packageName == null) {
            return;
        }
        final CloudUninstallReceipt receipt;
        try {
            receipt = this.installImplementation.uninstallReceipt(options);
            receipt.bindExecutionOptions(options.getDpVersion(), options.isReboot(), options.getRebootDelay());
            Outcome prior = receipt.inspect();
            if (prior != Outcome.ABSENT) {
                notifyOutcome(options, packageName, prior == Outcome.COMPLETED ? UninstallStatus.COMPLETED
                        : UninstallStatus.UNKNOWN, null);
                return;
            }
            DeploymentPackage dp = this.deploymentAdmin.getDeploymentPackage(packageName);
            String url = this.installImplementation.getDeployedPackages().getProperty(packageName);
            if ((dp == null) != (url == null)) {
                notifyOutcome(options, packageName, UninstallStatus.UNKNOWN, null);
                return;
            }
            try {
                receipt.issue(url, dp == null ? "" : dp.getVersion().toString(), StandardCharsets.ISO_8859_1);
            } catch (IOException admissionFailure) {
                // Publication may have succeeded before a directory sync failed.
                Outcome observed = receipt.inspect();
                if (observed == Outcome.ABSENT) {
                    throw admissionFailure;
                }
                notifyOutcome(options, packageName, observed == Outcome.COMPLETED ? UninstallStatus.COMPLETED
                        : UninstallStatus.UNKNOWN, admissionFailure);
                return;
            }
            try {
                if (dp != null) {
                    dp.uninstall();
                }
                receipt.complete(StandardCharsets.ISO_8859_1);
            } catch (Exception uncertain) {
                notifyOutcome(options, packageName, UninstallStatus.UNKNOWN, uncertain);
                return;
            }
        } catch (Exception failure) {
            throw KuraException.internalError(failure);
        }
        notifyOutcome(options, packageName, UninstallStatus.COMPLETED, null);
        if (options.isReboot()) {
            this.callback.rebootAfterDeployment(options.getRebootDelay());
        }
    }
}
