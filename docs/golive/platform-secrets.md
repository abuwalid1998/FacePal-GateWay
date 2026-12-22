# The platform's own secrets

Alertmanager's webhook addresses and Grafana's sign-in secret live in Vault. External Secrets copies
them into the `observability` namespace within ten minutes (ADR-0090). Owner: security-lead.

1. Trust Vault's certificate on your machine:

   ```bash
   kubectl -n vault get configmap vault-ca -o jsonpath='{.data.ca\.crt}' > vault-ca.crt && export VAULT_CACERT=$PWD/vault-ca.crt
   ```

2. Put the three addresses from the on-call tool in files, one address per file with no newline at
   the end, then store them. `@file` keeps them out of the shell's history:

   ```bash
   vault kv put kv/facepal/platform/alertmanager on-call-url=@on-call tickets-url=@tickets watchdog-url=@watchdog
   ```

3. Do the same with the secret of the Keycloak client `grafana`:

   ```bash
   vault kv put kv/facepal/platform/grafana client-secret=@grafana
   ```

4. Delete the files. Both lines must say `SecretSynced`:

   ```bash
   kubectl -n observability get externalsecrets
   ```

Alertmanager picks up a changed address by itself. Grafana reads its secret when it starts, so
restart it after a change.
