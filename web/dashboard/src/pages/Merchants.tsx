// Merchants (ME-01 to ME-03, ADR-0044): the bank's merchants with the billing month's figures
// (the merchant statement's own lines, so the totals agree with it), one merchant's dossier
// (masked account, counts that open its payment requests, refunds, suspensions and the bank's
// alerts on it), and its payment requests. Suspending and reinstating are actions through
// ActionForm, offered only as `allowed_actions` lists them. No IBAN or customer data is shown.
import { useEffect, useState, type FormEvent } from "react";
import { ApiError, getJson, type Me, type Page } from "../api";
import { ActionForm } from "../components/ActionForm";
import { dateTime, shortTime } from "../format";
import { ALERT_STATUSES, alertTypeText } from "../fraud";
import { useI18n, type Key } from "../i18n";
import {
  MERCHANT_STATUSES,
  PAYMENT_STATUSES,
  orderedCounts,
  ratePercent,
  shiftMonth,
  validMonth,
  validQuery,
  type ActivityLine,
  type Merchant,
  type MerchantDetail,
  type MerchantList,
  type MerchantPayment,
  type MerchantStatus,
  type RiskLevel,
} from "../merchants";
import { formatAmount } from "../money";
import { navigate, useLocation } from "../router";

const go = (href: string) => (e: { preventDefault(): void }) => {
  e.preventDefault();
  navigate(href);
};

type Load = "loading" | "idle" | "denied" | "missing" | "failed";

function failure(e: unknown): Load {
  if (e instanceof ApiError && e.status === 403) return "denied";
  if (e instanceof ApiError && (e.status === 404 || e.status === 400)) return "missing";
  return "failed";
}

function Problem({ state }: { state: Load }) {
  const { t } = useI18n();
  if (state === "loading") return <p aria-busy="true">{t("loading")}</p>;
  if (state === "denied")
    return (
      <div className="denied" role="alert">
        <h2>{t("notPermitted")}</h2>
        <p>{t("notPermittedHelp")}</p>
      </div>
    );
  if (state === "missing")
    return (
      <p className="notice" role="alert">
        {t("me.notFound")}
      </p>
    );
  return (
    <p className="notice" role="status">
      {t("failed")}
    </p>
  );
}

/** "2026-12" as the locale writes a month, without a time zone moving it. */
function monthName(month: string, locale: string): string {
  if (!validMonth(month)) return month;
  const [y, m] = month.split("-").map(Number);
  return new Intl.DateTimeFormat(locale, { timeZone: "UTC", month: "long", year: "numeric" }).format(Date.UTC(y!, m! - 1, 1));
}

export function Merchants({ me, path }: { me: Me; path: string }) {
  const { t } = useI18n();
  const { search } = useLocation();
  const [, , rawId, sub] = path.split("/");
  const id = rawId ? decodeURIComponent(rawId) : undefined;
  return (
    <div className="page merchants">
      <header className="page-head">
        <h1>{t("module.merchants")}</h1>
      </header>
      {id ? <Dossier key={id} me={me} id={id} view={sub === "payments" ? "payments" : "overview"} search={search} /> : <List search={search} />}
    </div>
  );
}

function StatusMark({ status }: { status: MerchantStatus }) {
  const { t } = useI18n();
  const known = (MERCHANT_STATUSES as readonly string[]).includes(status);
  return (
    <span className={`me-status me-${status}`}>
      <span aria-hidden="true">{status === "ACTIVE" ? "✓" : status === "SUSPENDED" ? "⛔" : "○"}</span> {known ? t(`me.status.${status}` as Key) : status}
    </span>
  );
}

function RiskMark({ level }: { level?: RiskLevel }) {
  const { t } = useI18n();
  if (!level) return null;
  return (
    <span className={`me-risk me-risk-${level}`}>
      <span aria-hidden="true">{level === "high" ? "▲" : level === "medium" ? "◆" : "●"}</span> {t(`me.risk.${level}` as Key)}
    </span>
  );
}

// ME-01 ----------------------------------------------------------------------------------------

function List({ search }: { search: URLSearchParams }) {
  const { t, locale } = useI18n();
  const qs = search.toString();
  const month = search.get("month") ?? "";
  const status = search.get("status") ?? "";
  const q = search.get("q") ?? "";
  const [data, setData] = useState<MerchantList | null>(null);
  const [rows, setRows] = useState<Merchant[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [state, setState] = useState<Load>("loading");

  const query = (c?: string) => ({
    month: validMonth(month) ? month : undefined,
    status: (MERCHANT_STATUSES as readonly string[]).includes(status) ? status : undefined,
    q: validQuery(q) ? q : undefined,
    limit: "50",
    cursor: c,
  });

  useEffect(() => {
    const ctl = new AbortController();
    setState("loading");
    getJson<MerchantList>("/api/merchants", query(), ctl.signal)
      .then((d) => {
        setData(d);
        setRows(d.items);
        setCursor(d.next_cursor ?? null);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(failure(e));
      });
    return () => ctl.abort();
  }, [qs]); // the query is read from the URL, which qs stands for

  const more = async () => {
    if (!cursor) return;
    const p = await getJson<MerchantList>("/api/merchants", query(cursor));
    setRows((r) => [...r, ...p.items]);
    setCursor(p.next_cursor ?? null);
  };

  const shown = validMonth(month) ? month : (data?.month ?? "");
  const toMonth = (by: number) => () => {
    const next = new URLSearchParams(search);
    next.set("month", shiftMonth(shown, by));
    navigate(`/merchants?${next.toString()}`);
  };

  return (
    <>
      <Filters key={`${qs}|${shown}`} month={shown} status={status} q={q} />
      {state !== "idle" || !data ? (
        <Problem state={state} />
      ) : (
        <section aria-labelledby="me-month">
          <div className="section-head me-monthbar">
            <h2 id="me-month">{monthName(data.month, locale)}</h2>
            <div className="me-step">
              <button type="button" className="quiet" onClick={toMonth(-1)}>
                <span aria-hidden="true">‹</span> {t("me.prevMonth")}
              </button>
              <button type="button" className="quiet" onClick={toMonth(1)}>
                {t("me.nextMonth")} <span aria-hidden="true">›</span>
              </button>
            </div>
          </div>
          {data.activity_available ? (
            data.generated_at && (
              <p className="muted">
                {t("rp.builtAt")} <time dateTime={data.generated_at}>{dateTime(data.generated_at, locale)}</time>
              </p>
            )
          ) : (
            <p className="notice" role="status">
              {t("me.noFigures")}
            </p>
          )}
          {data.activity_available && data.totals.length > 0 && <TotalsTable month={data.month} totals={data.totals} />}
          {rows.length === 0 ? (
            <p className="empty">{t("me.empty")}</p>
          ) : (
            <table className="data me-list">
              <caption className="visually-hidden">{t("me.listCaption", { month: monthName(data.month, locale) })}</caption>
              <thead>
                <tr>
                  <th scope="col">{t("me.merchant")}</th>
                  <th scope="col">{t("me.category")}</th>
                  <th scope="col">{t("status")}</th>
                  <th scope="col" className="num">
                    {t("me.paymentsCount")}
                  </th>
                  <th scope="col" className="num">
                    {t("me.paymentValue")}
                  </th>
                  <th scope="col" className="num">
                    {t("me.refundRate")}
                  </th>
                  <th scope="col" className="num">
                    {t("me.net")}
                  </th>
                  <th scope="col">{t("me.risk")}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((m) => {
                  const href = `/merchants/${encodeURIComponent(m.id)}?month=${data.month}`;
                  const lines = m.activity ?? [];
                  const cells = (f: (l: ActivityLine) => string) =>
                    lines.map((l) => (
                      <div key={l.currency}>
                        <bdi>{f(l)}</bdi>
                      </div>
                    ));
                  return (
                    <tr key={m.id} className={m.risk_level === "high" ? "me-high" : undefined}>
                      <td>
                        <a href={href} onClick={go(href)}>
                          {m.name}
                        </a>{" "}
                        <bdi className="id muted">{m.id}</bdi>
                      </td>
                      <td>
                        <bdi>{m.category_code ?? ""}</bdi>
                      </td>
                      <td>
                        <StatusMark status={m.status} />
                      </td>
                      {lines.length === 0 ? (
                        <td colSpan={4} className="muted">
                          {data.activity_available ? t("me.noActivity") : "–"}
                        </td>
                      ) : (
                        <>
                          <td className="num">{cells((l) => String(l.payments))}</td>
                          <td className="num">{cells((l) => formatAmount(l.payment_value, l.currency, locale))}</td>
                          <td className="num">{cells((l) => (l.refund_rate ? ratePercent(l.refund_rate) : "–"))}</td>
                          <td className="num">{cells((l) => formatAmount(l.net, l.currency, locale))}</td>
                        </>
                      )}
                      <td>
                        <RiskMark level={m.risk_level} />
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          )}
          {cursor && (
            <button type="button" className="quiet" onClick={() => void more()}>
              {t("more")}
            </button>
          )}
          {data.activity_available && <p className="muted me-note">{t("me.riskNote")}</p>}
        </section>
      )}
    </>
  );
}

function Filters({ month, status, q }: { month: string; status: string; q: string }) {
  const { t } = useI18n();
  const [m, setM] = useState(month);
  const [s, setS] = useState(status);
  const [text, setText] = useState(q);
  const [tried, setTried] = useState(false);
  const bad = tried && !validQuery(text.trim());
  const submit = (e: FormEvent) => {
    e.preventDefault();
    setTried(true);
    const v = text.trim();
    if (!validQuery(v)) return;
    const next = new URLSearchParams();
    if (validMonth(m)) next.set("month", m);
    if (s) next.set("status", s);
    if (v) next.set("q", v);
    navigate(`/merchants?${next.toString()}`);
  };
  return (
    <form className="filters me-filters" role="search" aria-label={t("me.filters")} onSubmit={submit} noValidate>
      <label>
        {t("me.month")}
        <input type="month" value={m} min="2020-01" onChange={(e) => setM(e.target.value)} />
      </label>
      <label>
        {t("status")}
        <select value={s} onChange={(e) => setS(e.target.value)}>
          <option value="">{t("me.anyStatus")}</option>
          {MERCHANT_STATUSES.map((x) => (
            <option key={x} value={x}>
              {t(`me.status.${x}` as Key)}
            </option>
          ))}
        </select>
      </label>
      <label>
        {t("me.q")}
        <input
          value={text}
          maxLength={80}
          autoComplete="off"
          spellCheck={false}
          aria-invalid={bad || undefined}
          aria-describedby={bad ? "me-q-error" : undefined}
          onChange={(e) => setText(e.target.value)}
        />
      </label>
      <div className="filter-actions">
        <button type="submit">{t("me.apply")}</button>
      </div>
      {bad && (
        <p id="me-q-error" className="field-error">
          {t("me.qInvalid")}
        </p>
      )}
    </form>
  );
}

function TotalsTable({ month, totals }: { month: string; totals: MerchantList["totals"] }) {
  const { t, locale } = useI18n();
  return (
    <table className="data me-totals">
      <caption>{t("me.totalsCaption", { month: monthName(month, locale) })}</caption>
      <thead>
        <tr>
          <th scope="col">{t("me.currency")}</th>
          <th scope="col" className="num">
            {t("me.paymentsCount")}
          </th>
          <th scope="col" className="num">
            {t("me.paymentValue")}
          </th>
          <th scope="col" className="num">
            {t("me.refunds")}
          </th>
          <th scope="col" className="num">
            {t("me.refundValue")}
          </th>
          <th scope="col" className="num">
            {t("me.fees")}
          </th>
          <th scope="col" className="num">
            {t("me.net")}
          </th>
          <th scope="col" className="num">
            {t("me.disputes")}
          </th>
        </tr>
      </thead>
      <tbody>
        {totals.map((x) => (
          <tr key={x.currency}>
            <th scope="row">
              <bdi>{x.currency}</bdi>
            </th>
            <td className="num">{x.payments}</td>
            <td className="num">
              <bdi>{formatAmount(x.payment_value, x.currency, locale)}</bdi>
            </td>
            <td className="num">{x.refunds}</td>
            <td className="num">
              <bdi>{formatAmount(x.refund_value, x.currency, locale)}</bdi>
            </td>
            <td className="num">
              <bdi>{formatAmount(x.fees, x.currency, locale)}</bdi>
            </td>
            <td className="num me-net">
              <bdi>{formatAmount(x.net, x.currency, locale)}</bdi>
            </td>
            <td className="num">{x.disputes ?? "–"}</td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

// ME-02, ME-03 ---------------------------------------------------------------------------------

function Dossier({ me, id, view, search }: { me: Me; id: string; view: "overview" | "payments"; search: URLSearchParams }) {
  const { t, locale } = useI18n();
  const month = search.get("month") ?? "";
  const [m, setM] = useState<MerchantDetail | null>(null);
  const [state, setState] = useState<Load>("loading");
  const [reloads, setReloads] = useState(0);
  const [move, setMove] = useState<"suspend" | "reinstate" | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);
  const wanted = validMonth(month) ? month : undefined;

  useEffect(() => {
    const ctl = new AbortController();
    getJson<MerchantDetail>(`/api/merchants/${encodeURIComponent(id)}`, { month: wanted }, ctl.signal)
      .then((x) => {
        setM(x);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(failure(e));
      });
    return () => ctl.abort();
  }, [id, wanted, reloads]);

  if (state !== "idle" || !m) return <Problem state={state} />;

  const base = `/merchants/${encodeURIComponent(m.id)}`;
  const allowed = m.allowed_actions ?? [];
  const active = m.suspension && !m.suspension.lifted_at ? m.suspension : undefined;
  const finished = (msg: string) => {
    setOutcome(msg);
    setMove(null);
    setReloads((n) => n + 1);
  };
  const tab = (to: string, v: typeof view, key: Key) => (
    <a href={to} aria-current={view === v ? "page" : undefined} onClick={go(to)}>
      {t(key)}
    </a>
  );
  const fields: [Key, string | undefined][] = [
    ["me.account", m.masked_account],
    ["me.category", m.category_code],
    ["me.feePlan", m.fee_plan],
    ["me.onboarded", m.onboarded_at ? dateTime(m.onboarded_at, locale) : undefined],
    ["me.terminals", m.terminals === undefined ? undefined : String(m.terminals)],
  ];
  const back = `/merchants?month=${m.month}`;

  return (
    <div className="me-dossier">
      <p className="me-back">
        <a href={back} onClick={go(back)}>
          <span aria-hidden="true">‹</span> {t("me.all")}
        </a>
      </p>
      <section className="me-head" aria-labelledby="me-title">
        <h2 id="me-title">
          {m.name} <bdi className="id muted">{m.id}</bdi>
        </h2>
        <p className="me-headline">
          <StatusMark status={m.status} /> <RiskMark level={m.risk_level} />
        </p>
        {active && (
          <p className="note me-suspended">
            {t("me.suspendedSince", { date: active.created_at ? dateTime(active.created_at, locale) : "" })}
            {active.reason ? ` ${t("me.becauseOf", { reason: active.reason })}` : ""}
          </p>
        )}
        <dl className="fields">
          {fields
            .filter(([, v]) => v)
            .map(([k, v]) => (
              <div key={k}>
                <dt>{t(k)}</dt>
                <dd>
                  <bdi>{v}</bdi>
                </dd>
              </div>
            ))}
        </dl>
        {outcome && (
          <p className="outcome" role="status">
            {outcome}
          </p>
        )}
        {((allowed.includes("suspend_merchant") && m.status === "ACTIVE") || (allowed.includes("reinstate_merchant") && active)) && (
          <div className="filter-actions me-moves">
            {allowed.includes("suspend_merchant") && m.status === "ACTIVE" && (
              <button type="button" aria-expanded={move === "suspend"} onClick={() => setMove("suspend")}>
                {t("me.suspend")}
              </button>
            )}
            {allowed.includes("reinstate_merchant") && active && (
              <button type="button" aria-expanded={move === "reinstate"} onClick={() => setMove("reinstate")}>
                {t("me.reinstate")}
              </button>
            )}
          </div>
        )}
        {move === "suspend" && (
          <ActionForm
            me={me}
            action="suspend_merchant"
            target={m.id}
            params={{}}
            title={t("me.suspend")}
            submit={t("ex.send")}
            doneText={t("me.suspended")}
            cancel={() => setMove(null)}
            done={finished}
          >
            {() => <p className="muted">{t("me.suspendHelp")}</p>}
          </ActionForm>
        )}
        {move === "reinstate" && active && (
          <ActionForm
            me={me}
            action="reinstate_merchant"
            target={m.id}
            params={{ suspension_id: active.id }}
            title={t("me.reinstate")}
            submit={t("ex.send")}
            doneText={t("me.reinstated")}
            cancel={() => setMove(null)}
            done={finished}
          >
            {() => <p className="muted">{t("me.reinstateHelp")}</p>}
          </ActionForm>
        )}
      </section>
      <nav className="views" aria-label={t("me.views")}>
        {tab(`${base}?month=${m.month}`, "overview", "me.overview")}
        {tab(`${base}/payments`, "payments", "me.requests")}
      </nav>
      {view === "overview" ? <Overview me={me} m={m} /> : <Payments me={me} m={m} search={search} />}
    </div>
  );
}

function Overview({ me, m }: { me: Me; m: MerchantDetail }) {
  const { t, locale } = useI18n();
  const base = `/merchants/${encodeURIComponent(m.id)}`;
  const tx = me.modules.includes("transactions");
  const payLink = (id: string) => {
    const href = `/transactions/${encodeURIComponent(id)}`;
    return tx ? (
      <a href={href} onClick={go(href)}>
        <bdi className="id">{id}</bdi>
      </a>
    ) : (
      <bdi className="id">{id}</bdi>
    );
  };
  const counts = orderedCounts(m.payment_counts);
  const lines = m.activity ?? [];
  return (
    <>
      <section aria-labelledby="me-figures">
        <h3 id="me-figures">{t("me.figures", { month: monthName(m.month, locale) })}</h3>
        {!m.activity_available ? (
          <p className="notice" role="status">
            {t("me.noFigures")}
          </p>
        ) : lines.length === 0 ? (
          <p className="empty">{t("me.noActivity")}</p>
        ) : (
          <>
            {m.generated_at && (
              <p className="muted">
                {t("rp.builtAt")} <time dateTime={m.generated_at}>{dateTime(m.generated_at, locale)}</time>
              </p>
            )}
            <table className="data me-lines" aria-labelledby="me-figures">
              <thead>
                <tr>
                  <th scope="col">{t("me.currency")}</th>
                  <th scope="col" className="num">
                    {t("me.paymentsCount")}
                  </th>
                  <th scope="col" className="num">
                    {t("me.paymentValue")}
                  </th>
                  <th scope="col" className="num">
                    {t("me.refunds")}
                  </th>
                  <th scope="col" className="num">
                    {t("me.refundValue")}
                  </th>
                  <th scope="col" className="num">
                    {t("me.fees")}
                  </th>
                  <th scope="col" className="num">
                    {t("me.net")}
                  </th>
                  <th scope="col" className="num">
                    {t("me.refundRate")}
                  </th>
                  <th scope="col">{t("me.risk")}</th>
                  <th scope="col" className="num">
                    {t("me.disputes")}
                  </th>
                  <th scope="col" className="num">
                    {t("me.disputeRate")}
                  </th>
                </tr>
              </thead>
              <tbody>
                {lines.map((l) => (
                  <tr key={l.currency}>
                    <th scope="row">
                      <bdi>{l.currency}</bdi>
                    </th>
                    <td className="num">{l.payments}</td>
                    <td className="num">
                      <bdi>{formatAmount(l.payment_value, l.currency, locale)}</bdi>
                    </td>
                    <td className="num">{l.refunds}</td>
                    <td className="num">
                      <bdi>{formatAmount(l.refund_value, l.currency, locale)}</bdi>
                    </td>
                    <td className="num">
                      <bdi>{formatAmount(l.fees, l.currency, locale)}</bdi>
                    </td>
                    <td className="num me-net">
                      <bdi>{formatAmount(l.net, l.currency, locale)}</bdi>
                    </td>
                    <td className="num">{l.refund_rate ? ratePercent(l.refund_rate) : "–"}</td>
                    <td>
                      <RiskMark level={l.risk_level} />
                    </td>
                    <td className="num">{l.disputes ?? "–"}</td>
                    <td className="num">{l.dispute_rate ? ratePercent(l.dispute_rate) : "–"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            <p className="muted me-note">{t("me.riskNote")}</p>
          </>
        )}
      </section>

      <section aria-labelledby="me-counts">
        <h3 id="me-counts">{t("me.counts")}</h3>
        {counts.length === 0 ? (
          <p className="empty">{t("me.noCounts")}</p>
        ) : (
          <table className="data me-counts" aria-labelledby="me-counts">
            <thead>
              <tr>
                <th scope="col">{t("status")}</th>
                <th scope="col" className="num">
                  {t("me.requestCount")}
                </th>
              </tr>
            </thead>
            <tbody>
              {counts.map(([status, n]) => {
                const href = `${base}/payments?status=${encodeURIComponent(status)}`;
                return (
                  <tr key={status}>
                    <td>{status}</td>
                    <td className="num">
                      <a href={href} onClick={go(href)}>
                        {t("me.show", { count: n })}
                      </a>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
      </section>

      <section aria-labelledby="me-refunds">
        <h3 id="me-refunds">{t("me.recentRefunds")}</h3>
        {(m.recent_refunds ?? []).length === 0 ? (
          <p className="empty">{t("me.noRefunds")}</p>
        ) : (
          <table className="data me-refunds" aria-labelledby="me-refunds">
            <thead>
              <tr>
                <th scope="col">{t("created")}</th>
                <th scope="col">{t("paymentId")}</th>
                <th scope="col" className="num">
                  {t("amount")}
                </th>
                <th scope="col">{t("status")}</th>
              </tr>
            </thead>
            <tbody>
              {(m.recent_refunds ?? []).map((r) => (
                <tr key={r.refund_id}>
                  <td>{shortTime(r.created_at, locale)}</td>
                  <td>{payLink(r.payment_id)}</td>
                  <td className="num">
                    <bdi>{formatAmount(r.amount, r.currency, locale)}</bdi>
                  </td>
                  <td>{r.status ?? ""}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>

      <section aria-labelledby="me-suspensions">
        <h3 id="me-suspensions">{t("me.suspensions")}</h3>
        {(m.suspensions ?? []).length === 0 ? (
          <p className="empty">{t("me.noSuspensions")}</p>
        ) : (
          <table className="data me-suspensions" aria-labelledby="me-suspensions">
            <thead>
              <tr>
                <th scope="col">{t("me.suspendedAt")}</th>
                <th scope="col">{t("me.reason")}</th>
                <th scope="col">{t("me.madeBy")}</th>
                <th scope="col">{t("me.approvedBy")}</th>
                <th scope="col">{t("me.state")}</th>
              </tr>
            </thead>
            <tbody>
              {(m.suspensions ?? []).map((s) => (
                <tr key={s.id} className={s.lifted_at ? undefined : "me-inforce"}>
                  <td>{s.created_at ? shortTime(s.created_at, locale) : ""}</td>
                  <td>{s.reason ?? ""}</td>
                  <td>
                    <bdi className="id">{s.created_by ?? ""}</bdi>
                  </td>
                  <td>
                    <bdi className="id">{s.approved_by ?? ""}</bdi>
                  </td>
                  <td>{s.lifted_at ? t("me.lifted", { date: shortTime(s.lifted_at, locale) }) : t("me.inForce")}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>

      {m.fraud_alerts && (
        <section aria-labelledby="me-alerts">
          <h3 id="me-alerts">{t("me.alerts")}</h3>
          {m.fraud_alerts.length === 0 ? (
            <p className="empty">{t("me.noAlerts")}</p>
          ) : (
            <table className="data me-alerts" aria-labelledby="me-alerts">
              <thead>
                <tr>
                  <th scope="col">{t("me.alert")}</th>
                  <th scope="col">{t("created")}</th>
                  <th scope="col">{t("me.alertType")}</th>
                  <th scope="col">{t("me.priority")}</th>
                  <th scope="col">{t("status")}</th>
                  <th scope="col">{t("paymentId")}</th>
                </tr>
              </thead>
              <tbody>
                {m.fraud_alerts
                  .filter((a) => a.id)
                  .map((a) => {
                    const href = `/fraud/alerts/${encodeURIComponent(a.id!)}`;
                    return (
                      <tr key={a.id}>
                        <td>
                          {me.modules.includes("fraud_centre") ? (
                            <a href={href} onClick={go(href)}>
                              <bdi className="id">{a.id}</bdi>
                            </a>
                          ) : (
                            <bdi className="id">{a.id}</bdi>
                          )}
                        </td>
                        <td>{a.created_at ? shortTime(a.created_at, locale) : ""}</td>
                        <td>{a.type ? alertTypeText(t, a.type) : ""}</td>
                        <td>{a.priority ?? ""}</td>
                        <td>{a.status && ALERT_STATUSES.includes(a.status) ? t(`fds.${a.status}` as Key) : (a.status ?? "")}</td>
                        <td>{a.payment_id ? payLink(a.payment_id) : ""}</td>
                      </tr>
                    );
                  })}
              </tbody>
            </table>
          )}
        </section>
      )}
    </>
  );
}

function Payments({ me, m, search }: { me: Me; m: MerchantDetail; search: URLSearchParams }) {
  const { t, locale } = useI18n();
  const raw = search.get("status") ?? "";
  const status = (PAYMENT_STATUSES as readonly string[]).includes(raw) ? raw : "";
  const path = `/api/merchants/${encodeURIComponent(m.id)}/payments`;
  const [rows, setRows] = useState<MerchantPayment[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [state, setState] = useState<Load>("loading");

  useEffect(() => {
    const ctl = new AbortController();
    setState("loading");
    getJson<Page<MerchantPayment>>(path, { status: status || undefined, limit: "50" }, ctl.signal)
      .then((p) => {
        setRows(p.items);
        setCursor(p.next_cursor ?? null);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(failure(e));
      });
    return () => ctl.abort();
  }, [path, status]);

  const more = async () => {
    if (!cursor) return;
    const p = await getJson<Page<MerchantPayment>>(path, { status: status || undefined, limit: "50", cursor });
    setRows((r) => [...r, ...p.items]);
    setCursor(p.next_cursor ?? null);
  };
  const choose = (s: string) => navigate(`/merchants/${encodeURIComponent(m.id)}/payments${s ? `?status=${encodeURIComponent(s)}` : ""}`);
  const tx = me.modules.includes("transactions");

  return (
    <section aria-labelledby="me-pay">
      <h3 id="me-pay">{t("me.paymentsOf", { name: m.name })}</h3>
      <form className="filters me-filters" role="search" aria-label={t("me.paymentFilters")} onSubmit={(e) => e.preventDefault()}>
        <label>
          {t("status")}
          <select value={status} onChange={(e) => choose(e.target.value)}>
            <option value="">{t("me.anyStatus")}</option>
            {PAYMENT_STATUSES.map((s) => (
              <option key={s} value={s}>
                {s}
              </option>
            ))}
          </select>
        </label>
      </form>
      {state !== "idle" ? (
        <Problem state={state} />
      ) : rows.length === 0 ? (
        <p className="empty">{t("me.noPayments")}</p>
      ) : (
        <table className="data me-payments" aria-labelledby="me-pay">
          <thead>
            <tr>
              <th scope="col">{t("created")}</th>
              <th scope="col">{t("me.request")}</th>
              <th scope="col">{t("paymentId")}</th>
              <th scope="col" className="num">
                {t("amount")}
              </th>
              <th scope="col">{t("status")}</th>
              <th scope="col">{t("me.terminal")}</th>
              <th scope="col">{t("me.reasonCode")}</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((p) => {
              const href = p.payment_id ? `/transactions/${encodeURIComponent(p.payment_id)}` : "";
              return (
                <tr key={p.request_id}>
                  <td>{shortTime(p.created_at, locale)}</td>
                  <td>
                    <bdi className="id">{p.request_id}</bdi>
                  </td>
                  <td>
                    {p.payment_id && tx ? (
                      <a href={href} onClick={go(href)}>
                        <bdi className="id">{p.payment_id}</bdi>
                      </a>
                    ) : (
                      <bdi className="id">{p.payment_id ?? ""}</bdi>
                    )}
                  </td>
                  <td className="num">
                    <bdi>{formatAmount(p.amount, p.currency, locale)}</bdi>
                  </td>
                  <td>{p.status}</td>
                  <td>
                    <bdi className="id">{p.terminal_id ?? ""}</bdi>
                  </td>
                  <td>{p.reason_code ?? ""}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      )}
      {cursor && (
        <button type="button" className="quiet" onClick={() => void more()}>
          {t("more")}
        </button>
      )}
    </section>
  );
}
