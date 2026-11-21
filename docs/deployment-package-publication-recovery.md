# Finish a deployment package publication while Main is stopped

On a standard Core installation, a local or cloud deployment can finish installing a package and then stop between publishing the archive and updating its registry. Core package maintenance checks for the outstanding receipt at the resolved registry path. The deployment store owner can finish that original publication while Main is offline.

On the same gateway, obtain the SHA-256 from the original receipt retained for this operation. For the default registry the receipt is `/opt/eclipse/kura/packages/.dpa.properties.publication`. If the registry is a symbolic link, the receipt sits alongside its resolved target and uses the target's basename. Compare its digest with the one recorded for the interruption before running the command.

```sh
runuser -u kurad -- /usr/bin/java -cp \
  /opt/eclipse/kura/siblings/deployment/4s/org.eclipse.kura.core.deployment-2.0.0-SNAPSHOT.jar \
  org.eclipse.kura.core.deployment.download.DeploymentPackagePublicationRecovery \
  ORIGINAL_RECEIPT_SHA256
```

`RECONCILED` means the original archive and registry reached their recorded files and the reader retired the receipt. Continue the package maintenance transaction under its existing identifier. If recovery refuses, retain the original receipt, both staged files and the destination files for inspection. A missing receipt cannot establish the outcome of a previous deployment request.
