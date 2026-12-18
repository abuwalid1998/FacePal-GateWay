# 50 payments a second on one machine: overload, not a result

Run on 4 CPUs and 15 GB with every service, the simulators and k6 on the same machine.

- About a minute in, the dev Vault's transit decrypts timed out, so the FPID vault answered 500
  to device lookups and some approvals failed.
- k6 was then killed for memory (exit 137): each of up to 1,400 virtual users held a copy of
  3,000 phones. No summary was written, so the ledger check had nothing to compare (exit 1).

What changed because of it: k6 caps virtual users at 15 per payment a second and fails a run
that drops iterations (ADR-0051, As built). Rates above the 20 a second that passes locally
are measured in staging.
