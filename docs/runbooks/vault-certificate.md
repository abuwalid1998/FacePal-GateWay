# Vault's certificate

cert-manager renews `vault-tls` 60 days before it ends, but Vault keeps the old one until it is told
to read the files again. Do this once a year, after the renewal (ADR-0090). Owner: platform-lead.

1. See when the new certificate starts:

   ```bash
   kubectl -n vault get certificate vault-tls -o jsonpath='{.status.notBefore}{"\n"}{.status.notAfter}{"\n"}'
   ```

2. Tell each Vault pod to read it. This does not seal Vault or drop requests:

   ```bash
   for i in 0 1 2; do kubectl -n vault exec vault-$i -c vault -- sh -c 'kill -HUP $(pidof vault)'; done
   ```

3. Check the date Vault now shows:

   ```bash
   kubectl -n vault exec vault-0 -c vault -- sh -c 'echo | openssl s_client -connect 127.0.0.1:8200 2>/dev/null | openssl x509 -noout -enddate'
   ```

   If the image has no `openssl`, run the check from any pod that has it, against `vault.vault:8200`.

The CA itself lasts ten years. Replacing it needs both the old and the new certificate in the
`vault-ca` Bundle until every pod has restarted.
