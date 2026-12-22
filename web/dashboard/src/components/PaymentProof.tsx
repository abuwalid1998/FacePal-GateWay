// TX-05 and TX-06 (ADR-0075, ADR-0076): the messages the bank exchanged for a payment, and what the
// customer's phone signed, checked again now. Neither is fetched until someone opens it: each
// opening asks the bank or the trust engine, and is written to the audit log.
import { useEffect, useState, type ReactNode } from "react";
import { ApiError, getJson } from "../api";
import { dateTime } from "../format";
import { useI18n, type Key } from "../i18n";
import { formatAmount } from "../money";

export interface Message {
  type: string;
  direction: "sent" | "received";
  timestamp: string;
  status_code?: string;
  formatted?: unknown;
  raw_xml?: string;
}

export interface Evidence {
  key_id?: string;
  device_id?: string;
  /** Absent when the device's key is no longer registered, so nobody can say. */
  signature_valid?: boolean;
  differs?: string[];
  attestation?: string;
  liveness_evidence_sha256?: string;
  checked_at?: string;
  challenge?: Record<string, string | boolean | null>;
  masked: boolean;
}

const EXPLAINED = ["MESSAGES_NOT_OFFERED", "BANK_UNAVAILABLE", "EVIDENCE_NOT_KEPT", "EVIDENCE_CHECK_UNAVAILABLE", "EVIDENCE_NOT_READABLE"];
const SIGNED = ["request_id", "amount", "currency", "merchant_id", "merchant_name", "terminal_id", "step_up", "issued_at", "signed_at"];

function Panel<T>({ path, title, open: label, children }: { path: string; title: string; open: string; children: (body: T) => ReactNode }) {
  const { t } = useI18n();
  const [asked, setAsked] = useState(0);
  const [body, setBody] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!asked) return;
    const ctl = new AbortController();
    setBody(null);
    setError(null);
    getJson<T>(path, undefined, ctl.signal)
      .then(setBody)
      .catch((e: Error) => {
        if (e.name === "AbortError") return;
        const code = e instanceof ApiError ? e.code : "";
        setError(EXPLAINED.includes(code) ? t(`pp.${code}` as Key) : e instanceof ApiError && e.status === 403 ? t("notPermitted") : t("pp.failed"));
      });
    return () => ctl.abort();
    // The words are looked up when the answer arrives; a change of language does not ask the bank again.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [asked, path]);

  const waiting = asked > 0 && !body && !error;
  return (
    <section className="pp" aria-label={title}>
      <div className="section-head">
        <h3>{title}</h3>
        {!body && (
          <button type="button" className="button quiet" disabled={waiting} onClick={() => setAsked((n) => n + 1)}>
            {error ? t("retry") : label}
          </button>
        )}
      </div>
      <div aria-live="polite">
        {waiting && <p className="muted">{t("loading")}</p>}
        {error && <p className="notice">{error}</p>}
        {body && children(body)}
      </div>
    </section>
  );
}

/** One element of a message: its ISO name and its value, or the elements inside it. */
function Node({ name, value }: { name: string; value: unknown }) {
  if (Array.isArray(value)) return value.map((v, i) => <Node key={i} name={name} value={v} />);
  if (value !== null && typeof value === "object")
    return (
      <li>
        <span className="pp-name">{name}</span>
        <ul>
          {Object.entries(value).map(([k, v]) => (
            <Node key={k} name={k} value={v} />
          ))}
        </ul>
      </li>
    );
  return (
    <li>
      <span className="pp-name">{name}</span> <span className="pp-value">{String(value ?? "")}</span>
    </li>
  );
}

function MessageBody({ message }: { message: Message }) {
  const { t } = useI18n();
  const [raw, setRaw] = useState(false);
  const formatted = message.formatted && typeof message.formatted === "object" ? Object.entries(message.formatted) : [];
  const showRaw = message.raw_xml !== undefined && (raw || formatted.length === 0);
  return (
    <>
      {message.raw_xml !== undefined && formatted.length > 0 && (
        <button type="button" className="button quiet" aria-pressed={raw} onClick={() => setRaw(!raw)}>
          {t("pp.raw")}
        </button>
      )}
      {showRaw ? (
        <pre className="pp-xml" dir="ltr" tabIndex={0} aria-label={`${message.type} XML`}>
          {message.raw_xml}
        </pre>
      ) : (
        <ul className="pp-tree" dir="ltr">
          {formatted.map(([k, v]) => (
            <Node key={k} name={k} value={v} />
          ))}
        </ul>
      )}
    </>
  );
}

export function MessageTrail({ paymentId }: { paymentId: string }) {
  const { t, locale } = useI18n();
  return (
    <Panel<{ items: Message[]; masked: boolean }>
      key={paymentId}
      path={`/api/payments/${encodeURIComponent(paymentId)}/messages`}
      title={t("pp.messages")}
      open={t("pp.showMessages")}
    >
      {({ items, masked }) => (
        <>
          {masked && items.length > 0 && <p className="note">{t("pp.messagesMasked")}</p>}
          {items.length === 0 && <p className="muted">{t("pp.noMessages")}</p>}
          <ol className="pp-messages">
            {items.map((m, i) => (
              <li key={i}>
                <details>
                  <summary>
                    <bdi dir="ltr" className="pp-type">
                      {m.type}
                    </bdi>{" "}
                    {t(m.direction === "sent" ? "pp.sent" : "pp.received")}
                    {m.status_code && (
                      <>
                        {" "}
                        <bdi dir="ltr" className="pp-code">
                          {m.status_code}
                        </bdi>
                      </>
                    )}{" "}
                    <time dateTime={m.timestamp}>{dateTime(m.timestamp, locale, true)}</time>
                  </summary>
                  <MessageBody message={m} />
                </details>
              </li>
            ))}
          </ol>
        </>
      )}
    </Panel>
  );
}

export function SignatureEvidence({ paymentId }: { paymentId: string }) {
  const { t, locale } = useI18n();
  const verdict = (e: Evidence) =>
    e.signature_valid === undefined
      ? { tone: "unknown", mark: "?", text: t("pp.keyUnknown") }
      : e.signature_valid
        ? { tone: "valid", mark: "✓", text: t("pp.valid") }
        : { tone: "invalid", mark: "✕", text: t("pp.invalid") };
  const signed = (e: Evidence, k: string): string | undefined => {
    const v = e.challenge?.[k];
    if (v === undefined || v === null || k === "currency") return undefined;
    if (k === "amount") return formatAmount(String(v), String(e.challenge?.currency ?? ""), locale);
    if (k === "step_up") return t(v ? "pp.yes" : "pp.no");
    if (k.endsWith("_at")) return dateTime(String(v), locale, true);
    return String(v);
  };
  return (
    <Panel<Evidence>
      key={paymentId}
      path={`/api/payments/${encodeURIComponent(paymentId)}/evidence`}
      title={t("pp.evidence")}
      open={t("pp.showEvidence")}
    >
      {(e) => {
        const v = verdict(e);
        const rows: [string, string | undefined][] = [
          ...SIGNED.map((k): [string, string | undefined] => [t(`pp.f.${k}` as Key), signed(e, k)]),
          [t("pp.attestation"), e.attestation && t(`pp.att.${e.attestation}` as Key)],
          [t("pp.device"), e.device_id],
          [t("pp.key"), e.key_id],
          [t("pp.liveness"), e.liveness_evidence_sha256],
          [t("pp.checkedAt"), e.checked_at && dateTime(e.checked_at, locale, true)],
        ];
        return (
          <>
            <p className={`pp-verdict ${v.tone}`}>
              <span aria-hidden="true">{v.mark}</span> {v.text}
            </p>
            {e.differs && e.differs.length > 0 && (
              <p className="notice">
                {t("pp.differs")} {e.differs.map((k) => t(`pp.f.${k}` as Key)).join(", ")}
              </p>
            )}
            <h4>{t("pp.signedFields")}</h4>
            <dl className="fields">
              {rows
                .filter(([, value]) => value)
                .map(([k, value]) => (
                  <div key={k}>
                    <dt>{k}</dt>
                    <dd>
                      <bdi>{value}</bdi>
                    </dd>
                  </div>
                ))}
            </dl>
          </>
        );
      }}
    </Panel>
  );
}
