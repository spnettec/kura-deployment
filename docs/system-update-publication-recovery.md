# Recover an interrupted SystemUpdate publication

Use the original SystemUpdate basename and publication UUID from the receipt in the installed gateway's local verification directory. The receipt filename is `.publication-<SHA-256 of the UTF-8 script basename>.properties`. The verification directory for the standard installation is `/opt/eclipse/kura/data/persistance/verification`.

On the original gateway, use the installed command under the deployment store owner `kurad`.

```sh
runuser -u kurad -- /usr/bin/java -cp \
  /opt/eclipse/kura/siblings/deployment/4s/org.eclipse.kura.core.deployment-2.0.0-SNAPSHOT.jar \
  org.eclipse.kura.core.deployment.download.SystemUpdatePublicationRecovery \
  update-1.0.sh ORIGINAL-PUBLICATION-UUID
```

The command restores the prior files from the receipt's verified preimages. It preserves the displaced candidate and leaves a `ROLLED_BACK` receipt. When interrupted during restoration, invoke the same local command with the same publication UUID to complete the remaining restoration. A publication whose two candidate files are already intact follows normal commit reconciliation.

The restored files remain held for review. The receipt retains the interrupted publication's identity and the original file evidence. This command grants no script execution authority.
