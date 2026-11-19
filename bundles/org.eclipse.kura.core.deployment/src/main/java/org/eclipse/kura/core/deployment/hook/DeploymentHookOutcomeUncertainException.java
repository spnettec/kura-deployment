/*******************************************************************************
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.kura.core.deployment.hook;

import org.eclipse.kura.KuraErrorCode;
import org.eclipse.kura.KuraException;

/** The original hook operation may already have taken effect. */
public final class DeploymentHookOutcomeUncertainException extends KuraException {

    private static final long serialVersionUID = 1L;

    public DeploymentHookOutcomeUncertainException(Throwable cause) {
        super(KuraErrorCode.PROCESS_EXECUTION_ERROR, cause, "Deployment hook outcome is UNKNOWN");
    }
}
