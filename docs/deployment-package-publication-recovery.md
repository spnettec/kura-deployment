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

## Read a cloud job after maintenance

Use the issuing connection on the original gateway. Supply the original `job.id` and `dp.name` to `GET install/result` for an installation or `GET uninstall` for an uninstall. Read `dp.install.status` or `dp.uninstall.status` from the response.

A cloud installation that reached the durable `phase=returned` has a recorded archive and registry pair. Recovery publishes the remaining files and moves the original receipt to its job-specific completion name. An issued job with no durable completion evidence remains `UNKNOWN`. Keep its ID, receipt, registry and retained archive together. Use the read-only query for subsequent checks. The presence or absence of a bundle in Felix alone cannot establish the original outcome.

On Debian, Core checks for an outstanding deployment publication before unpacking a replacement. A Deployment addon upgrade can proceed with Main stopped. If the host stops after unpacking the addon, resume with `dpkg --configure kura-deployment` on the same installation. The package transition keeps Main masked until configuration finishes. Removing or purging the addon removes the installed handler. After reinstalling a compatible handler on that Root, the original job can be queried again. Package configuration success describes the Debian package transaction. The cloud job retains its own recorded outcome.
