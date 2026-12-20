# Key ceremony (stage Y.2): humans only

Owner: security-lead. Run once per site HSM before production, and again whenever a key is
rotated or an HSM replaced. No coding agent, script run by an agent, CI job or remote session
takes part. This page lists what the ceremony produces and how it is witnessed; the HSM
vendor's procedure gives the exact commands.

## People

- Ceremony administrator (security lead): runs the script, reads every step aloud.
- Two key officers, each holding a smart card or share and a PGP key; never the same person as
  the administrator.
- An independent witness (internal audit or the bank's representative) who signs the record.
- No one else in the room. Phones out of the room. The session is filmed where the site allows.

## Keys made

| Key | Where | Used by | Rotation |
|-----|-------|---------|----------|
| `instruction-key-1` | Site HSM partition `facepal-instructions` | transaction engine, signing bank instructions (ADR-0019) | yearly, or at once if exposure is suspected |
| Vault auto-unseal key | Site HSM | Vault at the site | with the HSM |
| SDK settings signing key | Site HSM | payment-request, signing SDK settings (ADR-0020) | yearly |
| Release signing for the connector | offline HSM | connector releases (stage O) | yearly |

## Steps

1. Check the room, the air-gapped laptop's seal and the HSM's tamper evidence; write the seal
   numbers into the record.
2. Initialise the HSM partition with the two officers' cards (quorum two of two).
3. Generate each key inside the HSM, non-exportable; write each key's label and public key
   fingerprint into the record. Private keys never leave the HSM.
4. Initialise Vault with HSM auto-unseal: `make vault ENV=production SITE=<site>` run by the
   administrator at the console, with `VAULT_RECOVERY_PGP_KEYS` set to the officers' PGP keys and
   `VAULT_INIT_OUT` on the ceremony's encrypted removable media. The script refuses to write
   inside the repository and refuses to overwrite. Each officer takes their encrypted share.
5. Publish the public keys where services and banks read them (tenant files, the connector's
   trust store) through a reviewed commit, after the ceremony.
6. Re-seal the laptop and the media; write the new seal numbers.

## Record

The record lists date, site, people, seal numbers before and after, key labels and public key
fingerprints, and each signature. It is stored with the evidence (write-once storage) and a
paper copy in the site safe. TODO(security-lead): date and witness for each site.
