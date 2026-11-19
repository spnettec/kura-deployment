/*******************************************************************************
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.core.deployment.hook;

import org.eclipse.kura.deployment.hook.RequestContext;

/** Carries the original deployment job to hooks that need a local authorization. */
public final class DeploymentRequestContext extends RequestContext {

    private final long jobId;

    public DeploymentRequestContext(String path, String requestType, long jobId) {
        super(path, requestType);
        this.jobId = jobId;
    }

    public long getJobId() {
        return this.jobId;
    }
}
