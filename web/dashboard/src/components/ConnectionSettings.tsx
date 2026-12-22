// IN-04 to IN-06 (ADR-0077): what the bank set for each of its connections, the form an engineer
// proposes a change with, the connection test, and every earlier version. The fields and their
// rules come from the service that owns them; the form only draws them. References to keys are
// shown, never a key.
import { useEffect, useState } from "react";
import { ApiError, getJson, type Me } from "../api";
import { ActionForm } from "./ActionForm";
import { dateTime } from "../format";
import { duration, useI18n, type Key } from "../i18n";

export const SERVICES = ["iburaq", "gateway", "reconciliation", "liquidity", "idplus", "follow_up_unit"] as const;

export interface SettingField {
  name: string;
  type: "text" | "reference" | "bic" | "date" | "time" | "amount" | "number" | "choice" | "networks";
  required: boolean;
  /** FacePal works with it; otherwise it is the bank's own record. */
  applied: boolean;
  default?: string;
  min?: number;
  max?: number;
  options?: string[];
}

type Values = Record<string, string>;

interface Version {
  version: number;
  settings: Values;
  changed_at?: string;
  changed_by?: string;
  approved_by?: string;
}

interface Settings extends Version {
  fields: SettingField[];
  testable: boolean;
  allowed_actions: string[];
}

interface Check {
  ok: boolean;
  latency_ms?: number;
  checked_at: string;
  certificate_expires_at?: string;
}

/** Why a value cannot be sent, as a key of the words, or null. The owner checks again, and more strictly. */
export function problem(f: SettingField, value: string): Key | null {
  const v = value.trim();
  if (!v) return f.required ? "cs.needed" : null;
  if (f.type === "number" && !(/^[0-9]{1,6}$/.test(v) && Number(v) >= (f.min ?? 0) && Number(v) <= (f.max ?? 999999))) return "cs.badNumber";
  if (f.type === "amount" && !(/^[0-9]{1,12}\.[0-9]{2}$/.test(v) && /[1-9]/.test(v))) return "cs.badAmount";
  if (f.type === "bic" && !/^[A-Z]{6}[A-Z0-9]{2}([A-Z0-9]{3})?$/.test(v)) return "cs.badBic";
  if (f.type === "reference" && !/^(vault|hsm|bank):[A-Za-z0-9][A-Za-z0-9._/-]{0,150}$/.test(v)) return "cs.badReference";
  return null;
}

/** The filled-in values, trimmed; the empty ones are left out. */
export const filled = (values: Values): Values =>
  Object.fromEntries(
    Object.entries(values)
      .map(([k, v]): [string, string] => [k, v.trim()])
      .filter(([, v]) => v !== ""),
  );

/** The settings that differ between two versions, by name. */
export const changed = (a: Values, b: Values): string[] => [...new Set([...Object.keys(a), ...Object.keys(b)])].filter((k) => a[k] !== b[k]).sort();

export function ConnectionSettings({ me }: { me: Me }) {
  const { t } = useI18n();
  const [hidden, setHidden] = useState(false);
  const [service, setService] = useState<string>(SERVICES[0]);
  if (hidden) return null;
  return (
    <section className="cs" aria-labelledby="cs-title">
      <h2 id="cs-title">{t("cs.title")}</h2>
      <p className="note">{t("cs.help")}</p>
      <label className="cs-service">
        {t("cs.service")}
        <select value={service} onChange={(e) => setService(e.target.value)}>
          {SERVICES.map((s) => (
            <option key={s} value={s}>
              {t(`cs.s.${s}` as Key)}
            </option>
          ))}
        </select>
      </label>
      <OneService key={service} me={me} service={service} denied={() => setHidden(true)} />
    </section>
  );
}

function OneService({ me, service, denied }: { me: Me; service: string; denied: () => void }) {
  const { t, locale } = useI18n();
  const [data, setData] = useState<Settings | null>(null);
  const [failed, setFailed] = useState(false);
  const [move, setMove] = useState<{ kind: "change" } | { kind: "back"; to: Version } | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);
  const [reloads, setReloads] = useState(0);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<Settings>(`/api/integrations/settings/${service}`, undefined, ctl.signal)
      .then((d) => {
        setData(d);
        setFailed(false);
      })
      .catch((e: unknown) => {
        if (ctl.signal.aborted) return;
        if (e instanceof ApiError && e.status === 403) denied();
        else setFailed(true);
      });
    return () => ctl.abort();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [service, reloads]);

  if (failed)
    return (
      <p className="notice" role="status">
        {t("cs.failed")}{" "}
        <button type="button" className="link" onClick={() => setReloads((n) => n + 1)}>
          {t("retry")}
        </button>
      </p>
    );
  if (!data) return <p aria-busy="true">{t("loading")}</p>;

  const mayChange = data.allowed_actions.includes("change_integration");
  const done = (msg: string) => {
    setOutcome(msg);
    setMove(null);
    setReloads((n) => n + 1);
  };
  const shown = (f: SettingField): string | null => data.settings[f.name] ?? (f.applied ? (f.default ?? null) : null);
  const group = (applied: boolean) => {
    const fields = data.fields.filter((f) => f.applied === applied);
    if (fields.length === 0) return null;
    return (
      <>
        <h3>{t(applied ? "cs.applied" : "cs.recorded")}</h3>
        <dl className="fields">
          {fields.map((f) => (
            <div key={f.name}>
              <dt>{t(`cs.f.${f.name}` as Key)}</dt>
              <dd>
                {shown(f) === null ? (
                  <span className="muted">{t("cs.notSet")}</span>
                ) : (
                  <>
                    <bdi>{f.type === "choice" ? choice(t, shown(f)!) : shown(f)}</bdi>
                    {data.settings[f.name] === undefined && <span className="muted"> {t("cs.default")}</span>}
                  </>
                )}
              </dd>
            </div>
          ))}
        </dl>
      </>
    );
  };

  return (
    <>
      {outcome && (
        <p className="outcome" role="status">
          {outcome}
        </p>
      )}
      <p className="muted">
        {data.version === 0 || !data.changed_at
          ? t("cs.never")
          : t("cs.inForce", { n: data.version, time: dateTime(data.changed_at, locale), by: data.changed_by ?? "", checker: data.approved_by ?? "" })}
      </p>
      {group(true)}
      {group(false)}
      {move === null && (
        <div className="filter-actions">
          {mayChange && (
            <button type="button" onClick={() => setMove({ kind: "change" })}>
              {t("cs.change")}
            </button>
          )}
          {mayChange && data.testable && <TestConnection service={service} />}
        </div>
      )}
      {move?.kind === "change" && <ChangeForm me={me} service={service} now={data} done={done} cancel={() => setMove(null)} />}
      {move?.kind === "back" && (
        <ActionForm
          key={move.to.version}
          me={me}
          action="change_integration"
          target={service}
          params={{ version: data.version, settings: move.to.settings }}
          title={t("cs.backTo", { n: move.to.version })}
          submit={t("cs.propose")}
          doneText={t("cs.done")}
          done={done}
          cancel={() => setMove(null)}
        >
          {() => <Differences from={data.settings} to={move.to.settings} />}
        </ActionForm>
      )}
      {data.version > 0 && <History service={service} inForce={data.version} mayChange={mayChange} reloads={reloads} back={(to) => setMove({ kind: "back", to })} />}
    </>
  );
}

const choice = (t: ReturnType<typeof useI18n>["t"], v: string): string => (["low", "substantial", "high", "sandbox", "pre-production", "production"].includes(v) ? t(`cs.o.${v}` as Key) : v);

/** What a change would alter, before and after, so the reader need not compare two lists. */
function Differences({ from, to }: { from: Values; to: Values }) {
  const { t } = useI18n();
  const names = changed(from, to);
  if (names.length === 0) return <p className="muted">{t("cs.same")}</p>;
  return (
    <ul className="cs-diff">
      {names.map((k) => (
        <li key={k}>
          {t(`cs.f.${k}` as Key)}: <bdi>{from[k] ?? t("cs.notSet")}</bdi> <span aria-hidden="true">⇒</span>
          <span className="visually-hidden">{t("cs.becomes")}</span> <strong>{to[k] ? <bdi>{to[k]}</bdi> : t("cs.notSet")}</strong>
        </li>
      ))}
    </ul>
  );
}

function ChangeForm({ me, service, now, done, cancel }: { me: Me; service: string; now: Settings; done: (m: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const [values, setValues] = useState<Values>(now.settings);
  const settings = filled(values);
  const wrong = now.fields.some((f) => problem(f, values[f.name] ?? "") !== null);
  const same = changed(now.settings, settings).length === 0;
  return (
    <ActionForm
      me={me}
      action="change_integration"
      target={service}
      params={wrong || same ? null : { version: now.version, settings }}
      title={t("cs.changeTitle", { service: t(`cs.s.${service}` as Key) })}
      submit={t("cs.propose")}
      doneText={t("cs.done")}
      done={done}
      cancel={cancel}
    >
      {(tried) => (
        <>
          <p className="muted">{t("cs.changeHelp")}</p>
          {now.fields.map((f) => {
            const value = values[f.name] ?? "";
            const bad = tried ? problem(f, value) : null;
            const id = `cs-${service}-${f.name}`;
            const common = {
              value,
              "aria-invalid": bad !== null || undefined,
              "aria-describedby": bad ? `${id}-error` : undefined,
              onChange: (e: { target: { value: string } }) => setValues({ ...values, [f.name]: e.target.value }),
            };
            return (
              <div key={f.name} className="cs-field">
                <label>
                  {t(`cs.f.${f.name}` as Key)}
                  {!f.required && <span className="muted"> {f.applied && f.default ? t("cs.orDefault", { v: f.default }) : t("cs.optional")}</span>}
                  {f.type === "choice" ? (
                    <select {...common}>
                      <option value="">{t("cs.choose")}</option>
                      {f.options?.map((o) => (
                        <option key={o} value={o}>
                          {choice(t, o)}
                        </option>
                      ))}
                    </select>
                  ) : (
                    <input
                      {...common}
                      type={f.type === "date" ? "date" : f.type === "time" ? "time" : "text"}
                      inputMode={f.type === "number" ? "numeric" : f.type === "amount" ? "decimal" : undefined}
                      dir={f.type === "text" ? "auto" : "ltr"}
                      autoComplete="off"
                      maxLength={200}
                      placeholder={f.type === "reference" ? "vault:kv/bank/name" : undefined}
                    />
                  )}
                </label>
                {bad && (
                  <p id={`${id}-error`} className="field-error">
                    {t(bad, { min: f.min ?? 0, max: f.max ?? 0 })}
                  </p>
                )}
              </div>
            );
          })}
          {!same && !wrong && <Differences from={now.settings} to={settings} />}
          {tried && same && !wrong && <p className="field-error">{t("cs.same")}</p>}
        </>
      )}
    </ActionForm>
  );
}

function TestConnection({ service }: { service: string }) {
  const { t, locale } = useI18n();
  const [state, setState] = useState<"idle" | "busy" | "failed" | Check>("idle");
  const run = () => {
    setState("busy");
    getJson<Check>(`/api/integrations/settings/${service}/connection`)
      .then(setState)
      .catch(() => setState("failed"));
  };
  return (
    <>
      <button type="button" className="quiet" disabled={state === "busy"} onClick={run}>
        {t("cs.test")}
      </button>
      <p className="cs-test" role="status">
        {state === "busy" && t("cs.testing")}
        {state === "failed" && t("cs.testFailed")}
        {typeof state === "object" && (
          <span className={state.ok ? "good" : "bad"}>
            <span aria-hidden="true">{state.ok ? "✓" : "✕"}</span>{" "}
            {t(state.ok ? "cs.testOk" : "cs.testBad", { time: dateTime(state.checked_at, locale), ms: duration(t, state.latency_ms ?? 0) })}
          </span>
        )}
      </p>
    </>
  );
}

/** IN-05: every approved version, newest first; rolling back proposes an earlier one's values again. */
function History({ service, inForce, mayChange, reloads, back }: { service: string; inForce: number; mayChange: boolean; reloads: number; back: (v: Version) => void }) {
  const { t, locale } = useI18n();
  const [items, setItems] = useState<Version[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [failed, setFailed] = useState(false);

  const load = (cursor?: string, signal?: AbortSignal) =>
    getJson<{ items: Version[]; next_cursor?: string | null }>(`/api/integrations/settings/${service}/history`, { limit: "10", cursor }, signal)
      .then((page) => {
        setItems((before) => (cursor ? [...before, ...page.items] : page.items));
        setNext(page.next_cursor ?? null);
        setFailed(false);
      })
      .catch(() => {
        if (!signal?.aborted) setFailed(true);
      });

  useEffect(() => {
    const ctl = new AbortController();
    void load(undefined, ctl.signal);
    return () => ctl.abort();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [service, reloads]);

  return (
    <div className="cs-history">
      <h3>{t("cs.history")}</h3>
      {failed && <p className="notice">{t("cs.failed")}</p>}
      <ol>
        {items.map((v, i) => {
          const before = items[i + 1];
          return (
            <li key={v.version}>
              <p>
                <strong>{t(v.version === inForce ? "cs.versionInForce" : "cs.version", { n: v.version })}</strong>{" "}
                {v.changed_at && <time dateTime={v.changed_at}>{dateTime(v.changed_at, locale)}</time>}{" "}
                <span className="muted">{t("cs.people", { by: v.changed_by ?? "", checker: v.approved_by ?? "" })}</span>
              </p>
              {before ? <Differences from={before.settings} to={v.settings} /> : v.version === 1 && <Differences from={{}} to={v.settings} />}
              {mayChange && v.version !== inForce && (
                <button type="button" className="quiet" onClick={() => back(v)}>
                  {t("cs.backTo", { n: v.version })}
                </button>
              )}
            </li>
          );
        })}
      </ol>
      {next && (
        <button type="button" className="quiet" onClick={() => void load(next)}>
          {t("sdk.showEarlier")}
        </button>
      )}
    </div>
  );
}
