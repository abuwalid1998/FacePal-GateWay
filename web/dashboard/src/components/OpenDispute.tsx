// EX-08 (ADR-0063): open a customer dispute from the payment's detail. Shown only when the BFF
// offers `open_dispute`; one person opens it, and it lands in the Exceptions queue as an EX-08.
import { useState } from "react";
import type { Me, PaymentDetail } from "../api";
import { DISPUTE_CHANNELS, DISPUTE_KINDS, SCHEME_REFERENCE, disputeParams, type DisputeForm } from "../disputes";
import { useI18n, type Key } from "../i18n";
import { ActionForm } from "./ActionForm";

export function OpenDispute({ me, payment }: { me: Me; payment: PaymentDetail }) {
  const { t } = useI18n();
  const [open, setOpen] = useState(false);
  const [done, setDone] = useState<string | null>(null);
  const [form, setForm] = useState<DisputeForm>({ kind: "", channel: "", scheme_reference: "" });
  const card = payment.funding_source_type === "card_token";
  const params = disputeParams(form, card);
  const ref = form.scheme_reference.trim();
  const refBad = card && ref !== "" && !SCHEME_REFERENCE.test(ref);

  if (done) {
    return (
      <p className="outcome" role="status">
        {done}
      </p>
    );
  }
  if (!open) {
    return (
      <p>
        <button type="button" className="quiet" onClick={() => setOpen(true)}>
          {t("dsp.open")}
        </button>
      </p>
    );
  }
  return (
    <ActionForm
      me={me}
      action="open_dispute"
      target={payment.id}
      params={params}
      title={t("dsp.open")}
      submit={t("dsp.submit")}
      doneText={t("dsp.done")}
      done={(message) => setDone(message)}
      cancel={() => setOpen(false)}
      reasonLabel="dsp.note"
    >
      {(tried) => (
        <>
          <label>
            {t("dsp.kind")}
            <select required value={form.kind} onChange={(e) => setForm((f) => ({ ...f, kind: e.target.value }))}>
              <option value="">{t("ex.choose")}</option>
              {DISPUTE_KINDS.map((k) => (
                <option key={k} value={k}>
                  {t(`dk.${k}` as Key)}
                </option>
              ))}
            </select>
          </label>
          <label>
            {t("dsp.channel")}
            <select required value={form.channel} onChange={(e) => setForm((f) => ({ ...f, channel: e.target.value }))}>
              <option value="">{t("ex.choose")}</option>
              {DISPUTE_CHANNELS.map((c) => (
                <option key={c} value={c}>
                  {t(`dc.${c}` as Key)}
                </option>
              ))}
            </select>
          </label>
          {card && (
            <>
              <label>
                {t("dsp.scheme")}
                <input
                  value={form.scheme_reference}
                  maxLength={40}
                  autoComplete="off"
                  aria-invalid={refBad || undefined}
                  aria-describedby="dsp-scheme-help"
                  onChange={(e) => setForm((f) => ({ ...f, scheme_reference: e.target.value }))}
                />
              </label>
              <p id="dsp-scheme-help" className="muted">
                {t("dsp.schemeHelp")}
              </p>
            </>
          )}
          {tried && params === null && <p className="field-error">{refBad ? t("dsp.schemeBad") : t("dsp.missing")}</p>}
        </>
      )}
    </ActionForm>
  );
}
