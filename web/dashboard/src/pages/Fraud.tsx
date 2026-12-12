// Fraud centre (FD-01 to FD-10, ADR-0041): the alert queue with service-level countdowns, held
// payments with the time left, cases, watchlists, rules and statistics. Every button is one of
// the `allowed_actions` the BFF sent, and every change is an action with a reason.
import { useEffect, useState, type FormEvent, type ReactNode } from "react";
import { ApiError, getJson, type Me, type Query } from "../api";
import { ActionForm } from "../components/ActionForm";
import { RiskPanel } from "../components/RiskPanel";
import { dueText } from "../exceptions";
import { dateTime, shortTime } from "../format";
import {
  ALERT_STATUSES,
  ALERT_TYPES,
  BAND_MARK,
  PRIORITIES,
  alertTypeText,
  bandText,
  closedAlert,
  falsePositiveRate,
  flashes,
  queueOrder,
  slaDue,
  truePositiveRate,
  viewOf,
  type Alert,
  type Band,
  type FraudPage,
  type FraudStats,
  type Held,
  type View,
} from "../fraud";
import { useI18n, type Key } from "../i18n";
import { formatAmount } from "../money";
import { navigate, useLocation } from "../router";
import { Cases, Rules, Watchlists } from "./FraudCases";

export const go = (href: string) => (e: { preventDefault(): void }) => {
  e.preventDefault();
  navigate(href);
};

/** A clock for countdowns. */
export function useNow(tick: number) {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const id = window.setInterval(() => setNow(Date.now()), tick);
    return () => window.clearInterval(id);
  }, [tick]);
  return now;
}

export type Load = "loading" | "idle" | "failed" | "denied";

export function Denied() {
  const { t } = useI18n();
  return (
    <div className="denied" role="alert">
      <h2>{t("notPermitted")}</h2>
      <p>{t("notPermittedHelp")}</p>
    </div>
  );
}

export const stateOf = (e: unknown): Load => (e instanceof ApiError && e.status === 403 ? "denied" : "failed");

export function Band({ band }: { band?: Band }) {
  const { t } = useI18n();
  if (!band) return null;
  return (
    <span className={`fd-band band-${band}`}>
      <span aria-hidden="true">{BAND_MARK[band]}</span> {bandText(t, band)}
    </span>
  );
}

export function PaymentLink({ id }: { id: string }) {
  const href = `/transactions/${encodeURIComponent(id)}`;
  return (
    <a href={href} onClick={go(href)}>
      <bdi className="id">{id}</bdi>
    </a>
  );
}

const TABS: [View, string, Key][] = [
  ["alerts", "/fraud", "fd.alerts"],
  ["holds", "/fraud/holds", "fd.holds"],
  ["cases", "/fraud/cases", "fd.cases"],
  ["watchlists", "/fraud/watchlists", "fd.watchlists"],
  ["rules", "/fraud/rules", "fd.rules"],
  ["stats", "/fraud/stats", "fd.stats"],
];

export function Fraud({ me, path }: { me: Me; path: string }) {
  const { t } = useI18n();
  const { view, id } = viewOf(path);
  return (
    <div className={`page fraud${id ? " with-detail" : ""}`}>
      <header className="page-head">
        <h1>{t("module.fraud_centre")}</h1>
        <nav className="views" aria-label={t("fd.views")}>
          {TABS.map(([v, href, key]) => (
            <a key={v} href={href} aria-current={view === v ? "page" : undefined} onClick={go(href)}>
              {t(key)}
            </a>
          ))}
        </nav>
      </header>
      {view === "alerts" && <Alerts me={me} selected={id} />}
      {view === "holds" && <Holds me={me} />}
      {view === "cases" && <Cases me={me} selected={id} />}
      {view === "watchlists" && <Watchlists me={me} />}
      {view === "rules" && <Rules me={me} />}
      {view === "stats" && <Statistics />}
    </div>
  );
}

const ALERT_FILTERS = ["status", "priority", "type"] as const;

function Alerts({ me, selected }: { me: Me; selected?: string }) {
  const { t, locale } = useI18n();
  const { search } = useLocation();
  const now = useNow(1_000);
  const qs = search.toString();
  const applied: Query = Object.fromEntries(ALERT_FILTERS.map((f) => [f, search.get(f) ?? undefined]));
  const [draft, setDraft] = useState<Query>(applied);
  const [page, setPage] = useState<FraudPage<Alert>>({ items: [] });
  const [state, setState] = useState<Load>("loading");
  const [reloads, setReloads] = useState(0);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<FraudPage<Alert>>("/api/fraud/alerts", { ...applied, limit: "100" }, ctl.signal)
      .then((p) => {
        setPage(p);
        setState("idle");
      })
      .catch((e: unknown) => !ctl.signal.aborted && setState(stateOf(e)));
    // The queue moves on its own (new alerts, escalations): read it again every 30 seconds.
    const id = window.setTimeout(() => setReloads((n) => n + 1), 30_000);
    return () => {
      ctl.abort();
      window.clearTimeout(id);
    };
  }, [qs, reloads]);

  if (state === "denied") return <Denied />;
  const rows = [...page.items].sort(queueOrder);
  const alert = selected ? rows.find((a) => a.id === selected) : undefined;
  const link = (id: string) => `/fraud/alerts/${encodeURIComponent(id)}${qs ? `?${qs}` : ""}`;
  const submit = (e: FormEvent) => {
    e.preventDefault();
    const q = new URLSearchParams();
    for (const f of ALERT_FILTERS) if (draft[f]) q.set(f, draft[f]!);
    navigate(`/fraud?${q.toString()}`);
  };
  const select = (k: (typeof ALERT_FILTERS)[number], label: Key, any: Key, values: readonly string[], text: (v: string) => string) => (
    <label>
      {t(label)}
      <select value={draft[k] ?? ""} onChange={(e) => setDraft((d) => ({ ...d, [k]: e.target.value }))}>
        <option value="">{t(any)}</option>
        {values.map((v) => (
          <option key={v} value={v}>
            {text(v)}
          </option>
        ))}
      </select>
    </label>
  );
  const unassignedP1 = rows.filter(flashes).length;
  return (
    <>
      <form className="filters fd-filters" onSubmit={submit} role="search" aria-label={t("fd.alertFilters")}>
        {select("status", "status", "anyStatus", ALERT_STATUSES, (s) => t(`fds.${s}` as Key))}
        {select("priority", "fd.priority", "fd.anyPriority", PRIORITIES, (p) => t(`fdp.${p}` as Key))}
        {select("type", "fd.type", "fd.anyType", ALERT_TYPES, (x) => alertTypeText(t, x))}
        <div className="filter-actions">
          <button type="submit">{t("search")}</button>
          <button
            type="button"
            className="quiet"
            onClick={() => {
              setDraft({});
              navigate("/fraud?");
            }}
          >
            {t("clear")}
          </button>
        </div>
      </form>
      {unassignedP1 > 0 && (
        <p className="fd-p1-banner" role="status">
          <span aria-hidden="true">!</span> {t("fd.unassignedP1", { n: unassignedP1 })}
        </p>
      )}
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      )}
      <div className="split">
        <div className="results" aria-busy={state === "loading"}>
          {state === "idle" && rows.length === 0 ? (
            <p className="empty">{t("fd.noAlerts")}</p>
          ) : (
            <table className="data fd-queue">
              <caption className="visually-hidden">{t("fd.queueCaption")}</caption>
              <thead>
                <tr>
                  <th scope="col">{t("fd.priority")}</th>
                  <th scope="col">{t("fd.type")}</th>
                  <th scope="col">{t("paymentId")}</th>
                  <th scope="col" className="num">
                    {t("fd.score")}
                  </th>
                  <th scope="col">{t("fd.serviceLevel")}</th>
                  <th scope="col">{t("status")}</th>
                  <th scope="col">{t("fd.assignee")}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((a) => {
                  const due = slaDue(a);
                  const late = due !== null && Date.parse(due.due) < now;
                  return (
                    <tr key={a.id} className={[a.id === selected ? "selected" : "", flashes(a) ? "fd-flash" : "", closedAlert(a) ? "fd-closed" : ""].join(" ").trim() || undefined}>
                      <td>
                        <a href={link(a.id)} onClick={go(link(a.id))} aria-current={a.id === selected ? "page" : undefined} className={`fd-prio prio-${a.priority}`}>
                          {a.priority}
                          <span className="visually-hidden">
                            {" "}
                            {t(`fdp.${a.priority}` as Key)}, <bdi>{a.id}</bdi>
                          </span>
                        </a>
                      </td>
                      <td>{alertTypeText(t, a.type)}</td>
                      <td>{a.payment_id ? <bdi className="id">{a.payment_id}</bdi> : ""}</td>
                      <td className="num">
                        {a.score ?? ""} <Band band={a.band} />
                      </td>
                      <td className={late ? "fd-late" : undefined}>
                        {due ? (
                          <>
                            <span className="fd-due-kind">{t(due.kind === "ack" ? "fd.toAck" : "fd.toResolve")}</span> {late && <span aria-hidden="true">⚠ </span>}
                            {dueText(t, due.due, now)}
                          </>
                        ) : a.closed_at ? (
                          <bdi dir="ltr">{shortTime(a.closed_at, locale)}</bdi>
                        ) : (
                          ""
                        )}
                      </td>
                      <td>
                        {t(`fds.${a.status}` as Key)}
                        {a.escalated_to && (
                          <span className="muted">
                            {" "}
                            {t("fd.escalatedTo", {
                              who: t(`fdrole.${a.escalated_to}` as Key),
                            })}
                          </span>
                        )}
                      </td>
                      <td>{a.assignee ? <bdi>{a.assignee === me.user_id ? t("fd.you") : a.assignee}</bdi> : <span className="muted">{t("fd.nobody")}</span>}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          )}
        </div>
        {selected && (
          <AlertDetail key={selected} me={me} alert={alert} allowed={page.allowed_actions ?? []} now={now} loaded={state === "idle"} done={() => setReloads((n) => n + 1)} />
        )}
      </div>
    </>
  );
}

type AlertMove = "take" | "escalate" | "fraud" | "genuine" | "case";

function AlertDetail({ me, alert: a, allowed, now, loaded, done }: { me: Me; alert?: Alert; allowed: string[]; now: number; loaded: boolean; done: () => void }) {
  const { t, locale } = useI18n();
  const [move, setMove] = useState<AlertMove | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);
  const close = (
    <a className="close" href="/fraud" onClick={go("/fraud")}>
      {t("close")}
    </a>
  );
  if (!a)
    return (
      <aside className="detail">
        {close}
        <p className="empty">{loaded ? t("fd.alertNotListed") : t("loading")}</p>
      </aside>
    );
  const open = !closedAlert(a);
  const moves: AlertMove[] = [];
  if (open && allowed.includes("update_fraud_alert")) {
    if (a.assignee !== me.user_id) moves.push("take");
    if (a.status !== "ESCALATED") moves.push("escalate");
    moves.push("fraud", "genuine");
  }
  if (open && allowed.includes("create_fraud_case") && !a.case_id && a.payment_id) moves.push("case");
  const params: Record<AlertMove, Record<string, unknown>> = {
    take: { status: "IN_REVIEW", assignee: me.user_id },
    escalate: { status: "ESCALATED" },
    fraud: { status: "CLOSED_FRAUD" },
    genuine: { status: "CLOSED_GENUINE" },
    case: { alert_ids: [a.id] },
  };
  const due = slaDue(a);
  const fields: [Key, ReactNode][] = [
    ["fd.type", alertTypeText(t, a.type)],
    ["status", t(`fds.${a.status}` as Key)],
    ["fd.raised", a.created_at && <bdi dir="ltr">{dateTime(a.created_at, locale, true)}</bdi>],
    ["fd.serviceLevel", due && dueText(t, due.due, now)],
    ["paymentId", a.payment_id && <PaymentLink id={a.payment_id} />],
    ["amount", a.amount && a.currency && <bdi>{formatAmount(a.amount, a.currency, locale)}</bdi>],
    ["merchant", a.merchant_id && <bdi className="id">{a.merchant_id}</bdi>],
    ["fd.device", a.device_id && <bdi className="id">{a.device_id}</bdi>],
    ["fd.faceFraud", a.fraud_type && <span className="ex-code">{a.fraud_type}</span>],
    ["fd.watchlist", a.watchlist_kind && t(`fdw.${a.watchlist_kind}` as Key)],
    ["fd.assignee", a.assignee && <bdi>{a.assignee}</bdi>],
    ["fd.case", a.case_id && <CaseLink id={a.case_id} />],
    ["fd.note", a.note],
  ];
  return (
    <aside className="detail fd-detail" aria-labelledby="fd-alert-title">
      <div className="section-head">
        <h2 id="fd-alert-title">
          {t("fd.alert")} <bdi className="id">{a.id}</bdi>
        </h2>
        {close}
      </div>
      <p className={`fd-prio-line prio-${a.priority}`}>
        <span className={`fd-prio prio-${a.priority}`}>{a.priority}</span> {t(`fdp.${a.priority}` as Key)}
      </p>
      <dl className="fields">
        {fields
          .filter(([, v]) => v)
          .map(([k, v]) => (
            <div key={k}>
              <dt>{t(k)}</dt>
              <dd>{v}</dd>
            </div>
          ))}
      </dl>
      {a.payment_id && <RiskPanel paymentId={a.payment_id} />}
      {outcome && (
        <p className="outcome" role="status">
          {outcome}
        </p>
      )}
      {moves.length > 0 && !move && (
        <div className="fix-buttons" role="group" aria-label={t("fd.alertActions")}>
          {moves.map((m) => (
            <button key={m} type="button" className={m === "fraud" ? "danger" : m === "take" ? undefined : "quiet"} onClick={() => setMove(m)}>
              {t(`fdm.${m}` as Key)}
            </button>
          ))}
        </div>
      )}
      {move && (
        <ActionForm
          key={move}
          me={me}
          action={move === "case" ? "create_fraud_case" : "update_fraud_alert"}
          target={move === "case" ? a.payment_id! : a.id}
          params={params[move]}
          title={t(`fdm.${move}` as Key)}
          submit={t("ex.send")}
          doneText={t(`fdd.${move}` as Key)}
          cancel={() => setMove(null)}
          done={(msg) => {
            setOutcome(msg);
            setMove(null);
            done();
          }}
        />
      )}
    </aside>
  );
}

export function CaseLink({ id }: { id: string }) {
  const href = `/fraud/cases/${encodeURIComponent(id)}`;
  return (
    <a href={href} onClick={go(href)}>
      <bdi className="id">{id}</bdi>
    </a>
  );
}

/** "12:05" left of a hold: minutes and seconds, so the last minutes are exact (FD-03). */
export function left(ms: number): string {
  const s = Math.max(0, Math.floor(ms / 1000));
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`;
}

function Holds({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const now = useNow(1_000);
  const [page, setPage] = useState<FraudPage<Held>>({ items: [] });
  const [state, setState] = useState<Load>("loading");
  const [reloads, setReloads] = useState(0);
  const [deciding, setDeciding] = useState<{
    id: string;
    decision: "release" | "decline";
  } | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<FraudPage<Held>>("/api/fraud/holds", { limit: "100" }, ctl.signal)
      .then((p) => {
        setPage(p);
        setState("idle");
      })
      .catch((e: unknown) => !ctl.signal.aborted && setState(stateOf(e)));
    const id = window.setTimeout(() => setReloads((n) => n + 1), 30_000);
    return () => {
      ctl.abort();
      window.clearTimeout(id);
    };
  }, [reloads]);

  if (state === "denied") return <Denied />;
  const may = (page.allowed_actions ?? []).includes("decide_hold");
  return (
    <>
      <p className="muted fd-lede">{t("fd.holdsHelp")}</p>
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      )}
      {outcome && (
        <p className="outcome" role="status">
          {outcome}
        </p>
      )}
      {deciding && (
        <ActionForm
          key={`${deciding.id}-${deciding.decision}`}
          me={me}
          action="decide_hold"
          target={deciding.id}
          params={{ decision: deciding.decision }}
          title={t(deciding.decision === "release" ? "fd.releaseTitle" : "fd.declineTitle", { id: deciding.id })}
          submit={t(deciding.decision === "release" ? "fd.release" : "fd.decline")}
          doneText={t(deciding.decision === "release" ? "fd.released" : "fd.declined")}
          cancel={() => setDeciding(null)}
          done={(msg) => {
            setOutcome(msg);
            setDeciding(null);
            setReloads((n) => n + 1);
          }}
        />
      )}
      <div className="results" aria-busy={state === "loading"}>
        {state === "idle" && page.items.length === 0 ? (
          <p className="empty">{t("fd.noHolds")}</p>
        ) : (
          <table className="data fd-holds">
            <thead>
              <tr>
                <th scope="col">{t("paymentId")}</th>
                <th scope="col" className="num">
                  {t("amount")}
                </th>
                <th scope="col">{t("merchant")}</th>
                <th scope="col">{t("riskBand")}</th>
                <th scope="col">{t("fd.timeLeft")}</th>
                {may && <th scope="col">{t("fd.decision")}</th>}
              </tr>
            </thead>
            <tbody>
              {page.items.map((h) => {
                const ms = Date.parse(h.hold_until) - now;
                return (
                  <tr key={h.payment_id} className={ms < 120_000 ? "fd-late" : undefined}>
                    <td>
                      <PaymentLink id={h.payment_id} />
                    </td>
                    <td className="num">
                      <bdi>{formatAmount(h.amount, h.currency, locale)}</bdi>
                    </td>
                    <td>{h.merchant_id ? <bdi className="id">{h.merchant_id}</bdi> : ""}</td>
                    <td>
                      <Band band={h.risk_band} />
                    </td>
                    <td>
                      {ms > 0 ? (
                        <>
                          <span className="fd-clock num" aria-hidden="true">
                            {left(ms)}
                          </span>
                          <span className="visually-hidden">{t("fd.declinesIn", { time: left(ms) })}</span>
                        </>
                      ) : (
                        t("fd.declining")
                      )}
                    </td>
                    {may && (
                      <td>
                        <div className="fd-hold-buttons">
                          <button
                            type="button"
                            onClick={() =>
                              setDeciding({
                                id: h.payment_id,
                                decision: "release",
                              })
                            }
                            aria-label={t("fd.releaseTitle", {
                              id: h.payment_id,
                            })}
                          >
                            {t("fd.release")}
                          </button>
                          <button
                            type="button"
                            className="danger"
                            onClick={() =>
                              setDeciding({
                                id: h.payment_id,
                                decision: "decline",
                              })
                            }
                            aria-label={t("fd.declineTitle", {
                              id: h.payment_id,
                            })}
                          >
                            {t("fd.decline")}
                          </button>
                        </div>
                      </td>
                    )}
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
      </div>
    </>
  );
}

/** datetime-local in the browser's zone to ISO 8601 UTC, and back. */
export const toIso = (local: string) => (local ? new Date(local).toISOString() : "");
export const toLocal = (iso?: string) => {
  if (!iso) return "";
  const d = new Date(iso);
  return new Date(d.getTime() - d.getTimezoneOffset() * 60_000).toISOString().slice(0, 16);
};

function Statistics() {
  const { t, locale } = useI18n();
  const { search } = useLocation();
  const from = search.get("from") ?? undefined;
  const to = search.get("to") ?? undefined;
  const [draft, setDraft] = useState({ from: from ?? "", to: to ?? "" });
  const [s, setS] = useState<FraudStats | null>(null);
  const [state, setState] = useState<Load>("loading");

  useEffect(() => {
    const ctl = new AbortController();
    setState("loading");
    getJson<FraudStats>("/api/fraud/stats", { from, to }, ctl.signal)
      .then((x) => {
        setS(x);
        setState("idle");
      })
      .catch((e: unknown) => !ctl.signal.aborted && setState(stateOf(e)));
    return () => ctl.abort();
  }, [from, to]);

  if (state === "denied") return <Denied />;
  const counts = (title: Key, keyName: Key, rows: Record<string, number>, text: (k: string) => string, byKey = false) => (
    <>
      <h2>{t(title)}</h2>
      <table className="data">
        <thead>
          <tr>
            <th scope="col">{t(keyName)}</th>
            <th scope="col" className="num">
              {t("fd.alertCount")}
            </th>
          </tr>
        </thead>
        <tbody>
          {Object.entries(rows)
            .sort((x, y) => (byKey ? x[0].localeCompare(y[0]) : y[1] - x[1]))
            .map(([k, n]) => (
              <tr key={k}>
                <td>{text(k)}</td>
                <td className="num">{n}</td>
              </tr>
            ))}
        </tbody>
      </table>
    </>
  );
  return (
    <>
      <form
        className="filters fd-period"
        role="search"
        aria-label={t("fc.period")}
        onSubmit={(e) => {
          e.preventDefault();
          const q = new URLSearchParams();
          if (draft.from) q.set("from", draft.from);
          if (draft.to) q.set("to", draft.to);
          navigate(`/fraud/stats?${q.toString()}`);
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
        <div className="fd-stats" aria-busy={state === "loading"}>
          {(s.from || s.to) && (
            <p className="muted">
              {s.from && <bdi dir="ltr">{dateTime(s.from, locale)}</bdi>} – {s.to && <bdi dir="ltr">{dateTime(s.to, locale)}</bdi>}
            </p>
          )}
          <dl className="ledger fd-figures">
            <div className="ledger-cell">
              <dt>{t("fd.alertsRaised")}</dt>
              <dd>{s.total}</dd>
              {s.open !== undefined && <dd className="muted">{t("fd.stillOpen", { n: s.open })}</dd>}
            </div>
            <div className="ledger-cell">
              <dt>{t("fd.truePositive")}</dt>
              <dd>{truePositiveRate(s)}</dd>
              <dd className="muted">{t("fd.closedAsFraud", { n: s.closed_fraud })}</dd>
            </div>
            <div className="ledger-cell">
              <dt>{t("fd.falsePositive")}</dt>
              <dd>{falsePositiveRate(s)}</dd>
              <dd className="muted">{t("fd.closedAsGenuine", { n: s.closed_genuine })}</dd>
            </div>
            <div className="ledger-cell">
              <dt>{t("fd.timeToClose")}</dt>
              <dd>{s.median_minutes_to_close == null ? "–" : t("fd.minutes", { n: s.median_minutes_to_close })}</dd>
              {s.breached !== undefined && <dd className={s.breached > 0 ? "alert" : "muted"}>{t("fd.breached", { n: s.breached })}</dd>}
            </div>
          </dl>
          <h2>{t("fd.valueSaved")}</h2>
          {s.value_saved.length === 0 ? (
            <p className="empty">{t("fd.nothingSaved")}</p>
          ) : (
            <ul className="fd-saved">
              {s.value_saved.map((v) => (
                <li key={v.currency}>
                  <bdi>{formatAmount(v.amount, v.currency, locale)}</bdi>
                </li>
              ))}
            </ul>
          )}
          {counts("fd.byType", "fd.type", s.by_type, (k) => alertTypeText(t, k))}
          {counts("fd.byPriority", "fd.priority", s.by_priority, (k) => ((PRIORITIES as string[]).includes(k) ? t(`fdp.${k}` as Key) : k), true)}
        </div>
      )}
    </>
  );
}
