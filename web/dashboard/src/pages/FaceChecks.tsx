// Face recognition (FC-01 to FC-06, ADR-0040): every face check behind every payment, the face
// fraud queue and statistics. Scores, steps and device evidence only: no face image, video or
// template exists to show, and the page says so (FC-05).
import { useEffect, useState, type FormEvent } from "react";
import { ApiError, getJson, newKey, postJson, type Me, type Query } from "../api";
import type { ActionView } from "../exceptions";
import { dateTime, shortTime } from "../format";
import { useI18n, type Key } from "../i18n";
import {
  FILTERS,
  FRAUD_TYPES,
  RESULTS,
  RESULT_ICON,
  SCORES,
  fraudText,
  rate,
  resultText,
  score,
  stepText,
  timeline,
  validScore,
  type Count,
  type FaceCheck,
  type FaceCheckPage,
  type Result,
  type Stats,
  type Step,
} from "../faceChecks";
import { navigate, useLocation } from "../router";

const go = (href: string) => (e: { preventDefault(): void }) => {
  e.preventDefault();
  navigate(href);
};

/** datetime-local in the browser's zone to ISO 8601 UTC, and back. */
const toIso = (local: string) => (local ? new Date(local).toISOString() : "");
const toLocal = (iso?: string) => {
  if (!iso) return "";
  const d = new Date(iso);
  return new Date(d.getTime() - d.getTimezoneOffset() * 60_000).toISOString().slice(0, 16);
};

type View = "all" | "fraud" | "stats";

export function FaceChecks({ me, path }: { me: Me; path: string }) {
  const { t } = useI18n();
  const sub = path.split("/")[2];
  const view: View = sub === "fraud" ? "fraud" : sub === "stats" ? "stats" : "all";
  const selected = sub && view === "all" ? decodeURIComponent(sub) : undefined;
  // The fraud queue tab is shown once the BFF says the roles open it (FC-03).
  const [fraudQueue, setFraudQueue] = useState(view === "fraud");
  const tab = (to: string, v: View, key: Key) => (
    <a href={to} aria-current={view === v ? "page" : undefined} onClick={go(to)}>
      {t(key)}
    </a>
  );
  return (
    <div className={`page face-checks${selected ? " with-detail" : ""}`}>
      <header className="page-head">
        <h1>{t("module.face_recognition")}</h1>
        <nav className="views" aria-label={t("fc.views")}>
          {tab("/face-checks", "all", "fc.all")}
          {fraudQueue && tab("/face-checks/fraud", "fraud", "fc.fraudQueue")}
          {tab("/face-checks/stats", "stats", "fc.stats")}
        </nav>
      </header>
      <p className="privacy" id="fc-privacy">
        <span aria-hidden="true">🔒</span> {t("fc.privacy")}
      </p>
      {view === "stats" ? (
        <Statistics onFraud={setFraudQueue} />
      ) : (
        <Checks key={view} me={me} fraud={view === "fraud"} selected={selected} onFraud={setFraudQueue} />
      )}
    </div>
  );
}

function Checks({ me, fraud, selected, onFraud }: { me: Me; fraud: boolean; selected?: string; onFraud: (v: boolean) => void }) {
  const { t, locale } = useI18n();
  const { search } = useLocation();
  const applied: Query = Object.fromEntries(FILTERS.map((f) => [f, search.get(f) ?? undefined]));
  const [draft, setDraft] = useState<Query>(applied);
  const [rows, setRows] = useState<FaceCheck[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [state, setState] = useState<"idle" | "loading" | "failed" | "denied">("loading");
  const [counts, setCounts] = useState<Record<string, number> | null>(null);
  const qs = search.toString();
  const base = fraud ? "/face-checks/fraud" : "/face-checks";
  const query = (cursorAt?: string): Query => ({ ...applied, ...(fraud ? { fraud_only: "true", result: undefined } : { fraud_type: undefined }), limit: "50", cursor: cursorAt });

  useEffect(() => {
    const ctl = new AbortController();
    setState("loading");
    getJson<FaceCheckPage>("/api/face-checks", query(), ctl.signal)
      .then((p) => {
        setRows(p.items);
        setCursor(p.next_cursor ?? null);
        if (p.fraud_queue !== undefined) onFraud(p.fraud_queue);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (ctl.signal.aborted) return;
        setState(e instanceof ApiError && e.status === 403 ? "denied" : "failed");
      });
    // FC-03: counts per attempt type for the same period.
    if (fraud)
      getJson<Stats>("/api/face-checks/stats", { from: applied.from, to: applied.to }, ctl.signal)
        .then((s) => setCounts(s.by_fraud_type ?? null))
        .catch(() => undefined);
    return () => ctl.abort();
  }, [qs, fraud]);

  const more = async () => {
    if (!cursor) return;
    const p = await getJson<FaceCheckPage>("/api/face-checks", query(cursor));
    setRows((r) => [...r, ...p.items]);
    setCursor(p.next_cursor ?? null);
  };

  const set = (k: string, v: string) => setDraft((d) => ({ ...d, [k]: v }));
  const submit = (e: FormEvent) => {
    e.preventDefault();
    const q = new URLSearchParams();
    for (const f of FILTERS) {
      const v = draft[f];
      if (!v) continue;
      if (f.endsWith("_min") || f.endsWith("_max")) {
        if (validScore(v)) q.set(f, v);
      } else q.set(f, v);
    }
    navigate(`${base}?${q.toString()}`);
  };
  const link = (id: string) => `/face-checks/${encodeURIComponent(id)}${qs ? `?${qs}` : ""}`;

  if (state === "denied") {
    return (
      <div className="denied" role="alert">
        <h2>{t("notPermitted")}</h2>
        <p>{t("notPermittedHelp")}</p>
      </div>
    );
  }
  return (
    <>
      <form className="filters fc-filters" onSubmit={submit} role="search" aria-label={t("fc.filters")}>
        {fraud ? (
          <label>
            {t("fc.attempt")}
            <select value={draft.fraud_type ?? ""} onChange={(e) => set("fraud_type", e.target.value)}>
              <option value="">{t("fc.anyAttempt")}</option>
              {FRAUD_TYPES.map((f) => (
                <option key={f} value={f}>
                  {f} {fraudText(t, f)}
                </option>
              ))}
            </select>
          </label>
        ) : (
          <label>
            {t("fc.result")}
            <select value={draft.result ?? ""} onChange={(e) => set("result", e.target.value)}>
              <option value="">{t("fc.anyResult")}</option>
              {RESULTS.map((r) => (
                <option key={r} value={r}>
                  {resultText(t, r)}
                </option>
              ))}
            </select>
          </label>
        )}
        <label>
          {t("fc.deviceModel")}
          <input value={draft.device_model ?? ""} maxLength={64} autoComplete="off" onChange={(e) => set("device_model", e.target.value.trim())} />
        </label>
        <label>
          {t("fc.sdkVersion")}
          <input value={draft.sdk_version ?? ""} maxLength={20} autoComplete="off" onChange={(e) => set("sdk_version", e.target.value.trim())} />
        </label>
        <label>
          {t("from")}
          <input type="datetime-local" value={toLocal(draft.from)} onChange={(e) => set("from", toIso(e.target.value))} />
        </label>
        <label>
          {t("to")}
          <input type="datetime-local" value={toLocal(draft.to)} onChange={(e) => set("to", toIso(e.target.value))} />
        </label>
        {SCORES.map((s) => (
          <fieldset key={s} className="score-range">
            <legend>{t(`fc.score.${s}` as Key)}</legend>
            {(["min", "max"] as const).map((end) => {
              const k = `${s}_${end}`;
              const v = draft[k] ?? "";
              return (
                <label key={end}>
                  {t(end === "min" ? "fc.min" : "fc.max")}
                  <input inputMode="decimal" placeholder={end === "min" ? "0.00" : "1.00"} value={v} aria-invalid={(v !== "" && !validScore(v)) || undefined} onChange={(e) => set(k, e.target.value.trim())} />
                </label>
              );
            })}
          </fieldset>
        ))}
        <div className="filter-actions">
          <button type="submit">{t("search")}</button>
          <button
            type="button"
            className="quiet"
            onClick={() => {
              setDraft({});
              navigate(`${base}?`);
            }}
          >
            {t("clear")}
          </button>
        </div>
      </form>

      {fraud && counts && (
        <ul className="ff-counts" aria-label={t("fc.countsByType")}>
          {FRAUD_TYPES.map((f) => (
            <li key={f}>
              <span className="ex-code">{f}</span> {fraudText(t, f)} <strong className="num">{counts[f] ?? 0}</strong>
            </li>
          ))}
        </ul>
      )}
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      )}
      <div className="split">
        <div className="results" aria-busy={state === "loading"}>
          {state === "idle" && rows.length === 0 ? (
            <p className="empty">{t(fraud ? "fc.noAttempts" : "fc.noChecks")}</p>
          ) : (
            <table className="data">
              <thead>
                <tr>
                  <th scope="col">{t("fc.time")}</th>
                  <th scope="col">{t(fraud ? "fc.attempt" : "fc.result")}</th>
                  {SCORES.map((s) => (
                    <th scope="col" className="num" key={s}>
                      {t(`fc.score.${s}` as Key)}
                    </th>
                  ))}
                  <th scope="col">{t("fc.deviceModel")}</th>
                  <th scope="col">{t("fc.sdkVersion")}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((c) => (
                  <tr key={c.id} className={c.id === selected ? "selected" : undefined}>
                    <td>
                      <a href={link(c.id)} onClick={go(link(c.id))} aria-current={c.id === selected ? "page" : undefined}>
                        {c.created_at ? shortTime(c.created_at, locale) : <bdi className="id">{c.id}</bdi>}
                      </a>
                    </td>
                    <td>{fraud && c.fraud_type ? <Attempt code={c.fraud_type} /> : <ResultMark result={c.result} />}</td>
                    {SCORES.map((s) => (
                      <td className="num" key={s}>
                        {score(c.scores?.[s])}
                      </td>
                    ))}
                    <td>{c.device?.model ?? ""}</td>
                    <td>
                      <bdi dir="ltr">{c.sdk_version ?? ""}</bdi>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {cursor && (
            <button type="button" className="quiet more" onClick={() => void more()}>
              {t("more")}
            </button>
          )}
        </div>
        {selected && <Detail key={selected} me={me} id={selected} />}
      </div>
    </>
  );
}

export function ResultMark({ result }: { result: Result }) {
  const { t } = useI18n();
  return (
    <span className={`fc-result fc-${result}`}>
      <span aria-hidden="true">{RESULT_ICON[result]}</span> {resultText(t, result)}
    </span>
  );
}

function Attempt({ code }: { code: string }) {
  const { t } = useI18n();
  return (
    <span>
      <span className="ex-code">{code}</span> {fraudText(t, code)}
    </span>
  );
}

function Detail({ me, id }: { me: Me; id: string }) {
  const { t, locale } = useI18n();
  const [c, setC] = useState<FaceCheck | null>(null);
  const [state, setState] = useState<"loading" | "idle" | "failed" | "missing">("loading");
  const [reloads, setReloads] = useState(0);
  const [outcome, setOutcome] = useState<string | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<FaceCheck>(`/api/face-checks/${encodeURIComponent(id)}`, undefined, ctl.signal)
      .then((x) => {
        setC(x);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(e instanceof ApiError && e.status === 404 ? "missing" : "failed");
      });
    return () => ctl.abort();
  }, [id, reloads]);

  const yesNo = (b?: boolean) => (b === undefined ? "" : t(b ? "fc.yes" : "fc.no"));
  return (
    <section className="detail fc-detail" aria-labelledby="fc-title" aria-busy={state === "loading"}>
      <h2 id="fc-title">
        {t("fc.check")} <bdi className="id">{id}</bdi>
      </h2>
      {state === "missing" && <p className="empty">{t("fc.notFound")}</p>}
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      )}
      {c && (
        <>
          <p className={`fc-verdict fc-${c.result}`}>
            <span aria-hidden="true">{RESULT_ICON[c.result]}</span> {resultText(t, c.result)}
            {c.failed_step && <span className="fc-because"> {t("fc.failedAt", { step: stepText(t, c.failed_step) })}</span>}
          </p>
          <dl className="fields">
            <div>
              <dt>{t("fc.time")}</dt>
              <dd>{c.created_at ? <bdi dir="ltr">{dateTime(c.created_at, locale, true)}</bdi> : ""}</dd>
            </div>
            {c.payment_id && (
              <div>
                <dt>{t("paymentId")}</dt>
                <dd>
                  <a href={`/transactions/${encodeURIComponent(c.payment_id)}`} onClick={go(`/transactions/${encodeURIComponent(c.payment_id)}`)}>
                    <bdi className="id">{c.payment_id}</bdi>
                  </a>
                </dd>
              </div>
            )}
            {c.reason_code && (
              <div>
                <dt>{t("fc.reason")}</dt>
                <dd>
                  <span className="ex-code">{c.reason_code}</span>
                </dd>
              </div>
            )}
            {c.fraud_type && (
              <div>
                <dt>{t("fc.attempt")}</dt>
                <dd>
                  <Attempt code={c.fraud_type} />
                </dd>
              </div>
            )}
            {c.label && (
              <div>
                <dt>{t("fc.label")}</dt>
                <dd>{t(`fcl.${c.label}` as Key)}</dd>
              </div>
            )}
          </dl>

          <h3>{t("fc.steps")}</h3>
          <ol className="fc-steps">
            {timeline(c).map((s) => (
              <li key={s.step} className={`fc-step-${s.state}`}>
                <span className="fc-step-mark" aria-hidden="true">
                  {s.state === "passed" ? "✓" : s.state === "failed" ? "×" : "–"}
                </span>
                <span className="step-name">{stepText(t, s.step)}</span>
                <span className="fc-step-state">{t(`fcst.${s.state}` as Key)}</span>
                <span className="num">{s.ms === undefined ? "" : t("ms", { n: s.ms })}</span>
              </li>
            ))}
          </ol>

          <h3>{t("fc.scores")}</h3>
          <dl className="fields">
            {SCORES.map((s) => (
              <div key={s}>
                <dt>{t(`fc.score.${s}` as Key)}</dt>
                <dd className="num">{score(c.scores?.[s])}</dd>
              </div>
            ))}
            <div>
              <dt>{t("fc.pulse")}</dt>
              <dd>
                {c.rppg_pulse === undefined ? "" : t(c.rppg_pulse ? "fc.pulseFound" : "fc.pulseMissing")}
                {c.scores?.rppg !== undefined && <> {t("fc.pulseQuality", { n: Math.round(c.scores.rppg * 100) })}</>}
              </dd>
            </div>
          </dl>

          <h3>{t("fc.device")}</h3>
          <dl className="fields">
            <div>
              <dt>{t("fc.camera")}</dt>
              <dd>{c.camera_integrity ? t(`fcc.${c.camera_integrity}` as Key) : ""}</dd>
            </div>
            <div>
              <dt>{t("fc.attestation")}</dt>
              <dd>{c.attestation ? t(`fca.${c.attestation}` as Key) : ""}</dd>
            </div>
            <div>
              <dt>{t("fc.deviceModel")}</dt>
              <dd>
                {c.device?.model ?? ""} {c.device?.os_version && <bdi dir="ltr">{c.device.os_version}</bdi>}
              </dd>
            </div>
            <div>
              <dt>{t("fc.rooted")}</dt>
              <dd>{yesNo(c.device?.rooted)}</dd>
            </div>
            <div>
              <dt>{t("fc.sdkVersion")}</dt>
              <dd>
                <bdi dir="ltr">{c.sdk_version ?? ""}</bdi>
              </dd>
            </div>
            <div>
              <dt>{t("fc.modelVersion")}</dt>
              <dd>
                <bdi dir="ltr">{c.model_version ?? ""}</bdi>
              </dd>
            </div>
            {c.device_id && (
              <div>
                <dt>{t("fc.deviceId")}</dt>
                <dd>
                  <bdi className="id">{c.device_id}</bdi>
                </dd>
              </div>
            )}
          </dl>

          {outcome && (
            <p className="outcome" role="status">
              {outcome}
            </p>
          )}
          {c.allowed_actions?.includes("label_face_check") && (
            <LabelForm
              me={me}
              check={c}
              done={(msg) => {
                setOutcome(msg);
                setReloads((n) => n + 1);
              }}
            />
          )}
        </>
      )}
    </section>
  );
}

/** FC-06: a label for model training, sent at once (no checker); the reason goes as its note. */
function LabelForm({ me, check, done }: { me: Me; check: FaceCheck; done: (msg: string) => void }) {
  const { t } = useI18n();
  const [label, setLabel] = useState(check.label ?? "");
  const [reason, setReason] = useState("");
  const [key, setKey] = useState(newKey);
  const [busy, setBusy] = useState(false);
  const [tried, setTried] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (ev: FormEvent) => {
    ev.preventDefault();
    setTried(true);
    if (!label || !reason.trim()) return;
    setBusy(true);
    setError(null);
    try {
      const a = await postJson<ActionView>("/api/actions", me.csrf_token, { action: "label_face_check", target: check.id, params: { label }, reason: reason.trim() }, key);
      if (a.status === "FAILED") setError(t("ex.gatewayRefused", { code: a.result_code ?? "" }));
      else {
        setReason("");
        setTried(false);
        setKey(newKey());
        done(t("fc.labelled", { label: t(`fcl.${label}` as Key) }));
      }
    } catch (err) {
      setError(t("ex.refused", { code: err instanceof ApiError ? err.code : "NETWORK" }));
    }
    setBusy(false);
  };

  const missingLabel = tried && !label;
  const missingReason = tried && !reason.trim();
  return (
    <form className="fix-form" onSubmit={(ev) => void submit(ev)} noValidate aria-labelledby="fc-label-title">
      <h4 id="fc-label-title">{t("fc.labelTitle")}</h4>
      <fieldset className="fc-labels" aria-invalid={missingLabel || undefined}>
        <legend>{t("fc.labelHelp")}</legend>
        {(["genuine", "confirmed_fraud"] as const).map((l) => (
          <label key={l}>
            <input type="radio" name="fc-label" value={l} checked={label === l} onChange={() => setLabel(l)} /> {t(`fcl.${l}` as Key)}
          </label>
        ))}
      </fieldset>
      {missingLabel && <p className="field-error">{t("fc.labelRequired")}</p>}
      <label>
        {t("ex.reason")}
        <textarea required maxLength={500} rows={2} value={reason} aria-invalid={missingReason || undefined} aria-describedby={missingReason ? "fc-reason-error" : undefined} onChange={(e) => setReason(e.target.value)} />
      </label>
      {missingReason && (
        <p id="fc-reason-error" className="field-error">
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
          {t("fc.sendLabel")}
        </button>
      </div>
    </form>
  );
}

function Statistics({ onFraud }: { onFraud: (v: boolean) => void }) {
  const { t, locale } = useI18n();
  const { search } = useLocation();
  const from = search.get("from") ?? undefined;
  const to = search.get("to") ?? undefined;
  const [draft, setDraft] = useState({ from: from ?? "", to: to ?? "" });
  const [s, setS] = useState<Stats | null>(null);
  const [state, setState] = useState<"idle" | "loading" | "failed" | "denied">("loading");

  useEffect(() => {
    const ctl = new AbortController();
    setState("loading");
    getJson<Stats>("/api/face-checks/stats", { from, to }, ctl.signal)
      .then((x) => {
        setS(x);
        onFraud(x.by_fraud_type !== undefined);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(e instanceof ApiError && e.status === 403 ? "denied" : "failed");
      });
    return () => ctl.abort();
  }, [from, to]);

  if (state === "denied") {
    return (
      <div className="denied" role="alert">
        <h2>{t("notPermitted")}</h2>
        <p>{t("notPermittedHelp")}</p>
      </div>
    );
  }
  const total = s?.total ?? 0;
  const results = s?.by_result ?? {};
  const steps = Object.entries(s?.by_failed_step ?? {}).sort((a, b) => b[1] - a[1]);
  return (
    <>
      <form
        className="filters fc-period"
        role="search"
        aria-label={t("fc.period")}
        onSubmit={(e) => {
          e.preventDefault();
          const q = new URLSearchParams();
          if (draft.from) q.set("from", draft.from);
          if (draft.to) q.set("to", draft.to);
          navigate(`/face-checks/stats?${q.toString()}`);
        }}
      >
        <label>
          {t("from")}
          <input type="datetime-local" value={toLocal(draft.from)} onChange={(e) => setDraft((d) => ({ ...d, from: toIso(e.target.value) }))} />
        </label>
        <label>
          {t("to")}
          <input type="datetime-local" value={toLocal(draft.to)} onChange={(e) => setDraft((d) => ({ ...d, to: toIso(e.target.value) }))} />
        </label>
        <div className="filter-actions">
          <button type="submit">{t("fc.show")}</button>
        </div>
      </form>
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      )}
      {s && (
        <div className="fc-stats" aria-busy={state === "loading"}>
          <p className="muted">
            {t("fc.statsPeriod", { n: total })} {s.from && <bdi dir="ltr">{dateTime(s.from, locale)}</bdi>} – {s.to && <bdi dir="ltr">{dateTime(s.to, locale)}</bdi>}
          </p>
          <dl className="ledger fc-rates">
            {RESULTS.map((r) => (
              <div className="ledger-cell" key={r}>
                <dt>
                  <span aria-hidden="true">{RESULT_ICON[r]}</span> {t(`fcrate.${r}` as Key)}
                </dt>
                <dd>{rate(results[r] ?? 0, total)}</dd>
                <dd className="muted">{t("fc.ofChecks", { n: results[r] ?? 0, total })}</dd>
              </div>
            ))}
          </dl>

          <h2>{t("fc.byCause")}</h2>
          {steps.length === 0 ? (
            <p className="empty">{t("fc.noFailures")}</p>
          ) : (
            <table className="data">
              <thead>
                <tr>
                  <th scope="col">{t("fc.failingStep")}</th>
                  <th scope="col" className="num">
                    {t("fc.checks")}
                  </th>
                  <th scope="col" className="num">
                    {t("fc.shareOfAll")}
                  </th>
                </tr>
              </thead>
              <tbody>
                {steps.map(([k, n]) => (
                  <tr key={k}>
                    <td>{stepText(t, k as Step)}</td>
                    <td className="num">{n}</td>
                    <td className="num">{rate(n, total)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          {s.by_fraud_type && (
            <>
              <h2>{t("fc.byType")}</h2>
              <table className="data">
                <thead>
                  <tr>
                    <th scope="col">{t("fc.attempt")}</th>
                    <th scope="col" className="num">
                      {t("fc.checks")}
                    </th>
                  </tr>
                </thead>
                <tbody>
                  {FRAUD_TYPES.map((f) => (
                    <tr key={f}>
                      <td>
                        <Attempt code={f} />
                      </td>
                      <td className="num">{s.by_fraud_type?.[f] ?? 0}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </>
          )}

          <Groups title={t("fc.byDevice")} keyName={t("fc.deviceModel")} rows={s.by_device_model} fraud={s.by_fraud_type !== undefined} />
          <Groups title={t("fc.bySdk")} keyName={t("fc.sdkVersion")} rows={s.by_sdk_version} fraud={s.by_fraud_type !== undefined} />
        </div>
      )}
    </>
  );
}

function Groups({ title, keyName, rows, fraud }: { title: string; keyName: string; rows: Count[]; fraud: boolean }) {
  const { t } = useI18n();
  return (
    <>
      <h2>{title}</h2>
      {rows.length === 0 ? (
        <p className="empty">{t("fc.noChecksPeriod")}</p>
      ) : (
        <table className="data">
          <thead>
            <tr>
              <th scope="col">{keyName}</th>
              <th scope="col" className="num">
                {t("fc.checks")}
              </th>
              <th scope="col" className="num">
                {t("fc.failureRate")}
              </th>
              {fraud && (
                <th scope="col" className="num">
                  {t("fc.attempts")}
                </th>
              )}
            </tr>
          </thead>
          <tbody>
            {rows.map((g) => (
              <tr key={g.key}>
                <td>
                  <bdi>{g.key}</bdi>
                </td>
                <td className="num">{g.total}</td>
                <td className="num">{rate(g.failed, g.total)}</td>
                {fraud && <td className="num">{g.fraud ?? 0}</td>}
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  );
}
