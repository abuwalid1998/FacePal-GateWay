// One proposal to the BFF (POST /api/actions): the action, its target and parameters, a reason
// for the audit log and a fresh Idempotency-Key per proposal (a retry of the same proposal keeps
// it). The answer says whether it ran, failed at the gateway or waits for a checker.
import { useState, type FormEvent, type ReactNode } from "react";
import { ApiError, newKey, postJson, type Me } from "../api";
import type { ActionView } from "../exceptions";
import { useI18n, type Key } from "../i18n";

export interface ActionFormProps {
  me: Me;
  action: string;
  target: string;
  /** The parameters, or null while the extra fields are not filled in correctly. */
  params: Record<string, unknown> | null;
  title: string;
  submit: string;
  /** Said when the action ran at once. */
  doneText: string;
  done: (message: string, ran: boolean) => void;
  cancel?: () => void;
  reasonLabel?: Key;
  children?: (tried: boolean) => ReactNode;
}

export function ActionForm({ me, action, target, params, title, submit, doneText, done, cancel, reasonLabel = "ex.reason", children }: ActionFormProps) {
  const { t } = useI18n();
  const [reason, setReason] = useState("");
  const [key] = useState(newKey);
  const [busy, setBusy] = useState(false);
  const [tried, setTried] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const id = `af-${action}-${target}`.replace(/[^A-Za-z0-9_-]/g, "_");

  const send = async (ev: FormEvent) => {
    ev.preventDefault();
    setTried(true);
    if (!reason.trim() || params === null) return;
    setBusy(true);
    setError(null);
    try {
      const a = await postJson<ActionView>("/api/actions", me.csrf_token, { action, target, params, reason: reason.trim() }, key);
      if (a.status === "FAILED") setError(t("fd.refusedBy", { code: a.result_code ?? "" }));
      else if (a.status === "PENDING") done(t("ex.sentForApproval", { who: a.checkers.join(", ") }), false);
      else done(doneText, true);
    } catch (err) {
      setError(
        t("ex.refused", {
          code: err instanceof ApiError ? err.code : "NETWORK",
        }),
      );
    }
    setBusy(false);
  };

  const missing = tried && !reason.trim();
  return (
    <form className="fix-form fd-form" onSubmit={(ev) => void send(ev)} noValidate aria-labelledby={`${id}-title`}>
      <h4 id={`${id}-title`}>{title}</h4>
      {children?.(tried)}
      <label>
        {t(reasonLabel)}
        <textarea
          required
          maxLength={1000}
          rows={2}
          value={reason}
          aria-invalid={missing || undefined}
          aria-describedby={missing ? `${id}-error` : undefined}
          onChange={(e) => setReason(e.target.value)}
        />
      </label>
      {missing && (
        <p id={`${id}-error`} className="field-error">
          {t("ex.reasonRequired")}
        </p>
      )}
      {error && (
        <p className="notice" role="alert">
          {error}
        </p>
      )}
      <div className="filter-actions">
        <button type="submit" disabled={busy}>
          {submit}
        </button>
        {cancel && (
          <button type="button" className="quiet" onClick={cancel}>
            {t("ex.cancel")}
          </button>
        )}
      </div>
    </form>
  );
}
