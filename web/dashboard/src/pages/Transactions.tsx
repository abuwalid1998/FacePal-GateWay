// Transactions (BRD TX-01 to TX-04): search by a single key or filters, a sortable list, saved
// filters per user, and the payment's detail with its status history and journey replay.
import { useEffect, useMemo, useState, type FormEvent } from "react";
import { ApiError, getJson, withQuery, type Me, type Page, type PaymentDetail, type PaymentSummary } from "../api";
import { ExportList } from "../components/ExportList";
import { PaymentNotes } from "../components/PaymentNotes";
import { JourneyReplay } from "../components/JourneyReplay";
import { OpenDispute } from "../components/OpenDispute";
import { PaymentLinks } from "../components/PaymentLinks";
import { MessageTrail, SignatureEvidence } from "../components/PaymentProof";
import { compareAmounts, dateTime, isoToLocal, localToIso, shortTime } from "../format";
import { useI18n, type Key } from "../i18n";
import type { JourneyEvent } from "../journey";
import { RiskPanel } from "../components/RiskPanel";
import { formatAmount } from "../money";
import { navigate, useLocation } from "../router";

export const STATUSES = ["CREATED", "HELD", "AUTHORISED", "SUBMITTED", "SENT", "UNKNOWN", "CREDITED", "FINAL", "DECLINED", "REJECTED", "EXPIRED", "CANCELLED", "REFUNDED"];
export const FILTERS = ["q", "status", "merchant_id", "amount_min", "amount_max", "from", "to"] as const;
type Filters = Partial<Record<(typeof FILTERS)[number], string>>;

/** TX-02: the columns a person may choose; the payment's ID is always shown. The names are the exported file's (TX-08). */
export const COLUMNS = ["status", "amount", "merchant_id", "created_at", "end_to_end_id", "channel", "customer_fpid", "masked_account"] as const;
type Column = (typeof COLUMNS)[number];
const SHOWN_AT_FIRST: Column[] = ["status", "amount", "merchant_id", "created_at"];

export const columnsKey = (userId: string) => `facepal.dashboard.columns.${userId}`;

function savedColumns(userId: string): Column[] {
  try {
    const saved = JSON.parse(window.localStorage.getItem(columnsKey(userId)) ?? "null") as unknown;
    if (Array.isArray(saved)) return COLUMNS.filter((c) => saved.includes(c));
  } catch {
    window.localStorage.removeItem(columnsKey(userId));
  }
  return SHOWN_AT_FIRST;
}

export const savedKey = (userId: string) => `facepal.dashboard.filters.${userId}`;

/** The free-text search can name a customer, so it is never kept in the browser (ASVS 8.2.2, finding W4-12). */
const savable = ({ q: _q, ...rest }: Filters): Filters => rest;

function filtersFrom(search: URLSearchParams): Filters {
  const f: Filters = {};
  for (const k of FILTERS) {
    const v = search.get(k);
    if (v) f[k] = v;
  }
  return f;
}

export function Transactions({ userId, paymentId, customers = false, me }: { userId: string; paymentId?: string; customers?: boolean; me?: Me }) {
  const { t, locale } = useI18n();
  const { search } = useLocation();
  const applied = useMemo(() => filtersFrom(search), [search]);
  const [draft, setDraft] = useState<Filters>(applied);
  const [rows, setRows] = useState<PaymentSummary[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [masked, setMasked] = useState(false);
  const [state, setState] = useState<"idle" | "loading" | "failed" | "denied">("idle");
  const [sort, setSort] = useState<{
    by: "created_at" | "amount";
    desc: boolean;
  }>({ by: "created_at", desc: true });
  const [restored, setRestored] = useState(false);
  const [mayExport, setMayExport] = useState(false);
  const [columns, setColumns] = useState<Column[]>(() => savedColumns(userId));

  // TX-02: saved filters persist per user; they come back when the page opens with none.
  useEffect(() => {
    if (Object.keys(applied).length > 0) return;
    const saved = window.localStorage.getItem(savedKey(userId));
    if (!saved) return;
    try {
      const f = JSON.parse(saved) as Filters;
      setRestored(true);
      navigate(withQuery(window.location.pathname, f));
    } catch {
      window.localStorage.removeItem(savedKey(userId));
    }
  }, [applied, userId]);

  useEffect(() => setDraft(applied), [applied]);

  useEffect(() => {
    const ctl = new AbortController();
    setState("loading");
    getJson<Page<PaymentSummary>>("/api/payments", { ...applied, limit: "50" }, ctl.signal)
      .then((p) => {
        setRows(p.items);
        setCursor(p.next_cursor ?? null);
        setMasked(p.masked ?? false);
        setMayExport(p.may_export ?? false);
        setState("idle");
      })
      .catch((e: Error) => {
        if (e.name === "AbortError") return;
        setState(e instanceof ApiError && e.status === 403 ? "denied" : "failed");
      });
    return () => ctl.abort();
  }, [applied]);

  const more = async () => {
    if (!cursor) return;
    const p = await getJson<Page<PaymentSummary>>("/api/payments", {
      ...applied,
      limit: "50",
      cursor,
    });
    setRows((r) => [...r, ...p.items]);
    setCursor(p.next_cursor ?? null);
  };

  const submit = (e: FormEvent) => {
    e.preventDefault();
    navigate(withQuery("/transactions", draft));
  };

  const sorted = useMemo(() => {
    const out = [...rows].sort((a, b) => (sort.by === "amount" ? compareAmounts(a.amount, b.amount) : a.created_at.localeCompare(b.created_at)));
    return sort.desc ? out.reverse() : out;
  }, [rows, sort]);

  const set = (k: keyof Filters, v: string) => setDraft((d) => ({ ...d, [k]: v || undefined }));
  const sortButton = (by: "created_at" | "amount", label: Key) => (
    <button type="button" className="sort" onClick={() => setSort((s) => ({ by, desc: s.by === by ? !s.desc : true }))}>
      {t(label)}
      <span aria-hidden="true">{sort.by === by ? (sort.desc ? " ↓" : " ↑") : ""}</span>
    </button>
  );
  const flip = (c: Column) => {
    const next = COLUMNS.filter((x) => (x === c) !== columns.includes(x));
    window.localStorage.setItem(columnsKey(userId), JSON.stringify(next));
    setColumns(next);
  };
  const label = (c: Column) => t(`col.${c}` as Key);
  const cell = (p: PaymentSummary, c: Column) => {
    switch (c) {
      case "status":
        return <span className={`status status-${p.status.toLowerCase()}`}>{p.status}</span>;
      case "amount":
        return <bdi>{formatAmount(p.amount, p.currency, locale)}</bdi>;
      case "created_at":
        return shortTime(p.created_at, locale);
      default:
        return p[c] ? <bdi>{p[c]}</bdi> : null;
    }
  };
  // A file has the amount's currency beside it, where the page writes them together.
  const fileColumns = ["payment_id", ...columns.flatMap((c) => (c === "amount" ? ["amount", "currency"] : [c]))];
  const ariaSort = (by: string) => (sort.by === by ? (sort.desc ? "descending" : "ascending") : "none");

  return (
    <div className={`page transactions${paymentId ? " with-detail" : ""}`}>
      <header className="page-head">
        <h1>{t("module.transactions")}</h1>
      </header>
      <form className="filters" onSubmit={submit} role="search">
        <label className="wide">
          {t("searchKey")}
          <input value={draft.q ?? ""} onChange={(e) => set("q", e.target.value.trim())} maxLength={64} autoComplete="off" />
        </label>
        <label>
          {t("status")}
          <select value={draft.status ?? ""} onChange={(e) => set("status", e.target.value)}>
            <option value="">{t("anyStatus")}</option>
            {STATUSES.map((s) => (
              <option key={s} value={s}>
                {s}
              </option>
            ))}
          </select>
        </label>
        <label>
          {t("merchant")}
          <input value={draft.merchant_id ?? ""} onChange={(e) => set("merchant_id", e.target.value.trim())} autoComplete="off" />
        </label>
        <label>
          {t("amountFrom")}
          <input value={draft.amount_min ?? ""} onChange={(e) => set("amount_min", e.target.value)} inputMode="decimal" pattern="^(0|[1-9][0-9]{0,11})\.[0-9]{2}$" placeholder="0.00" />
        </label>
        <label>
          {t("amountTo")}
          <input value={draft.amount_max ?? ""} onChange={(e) => set("amount_max", e.target.value)} inputMode="decimal" pattern="^(0|[1-9][0-9]{0,11})\.[0-9]{2}$" placeholder="0.00" />
        </label>
        <label>
          {t("from")}
          <input type="datetime-local" value={isoToLocal(draft.from)} onChange={(e) => set("from", localToIso(e.target.value) ?? "")} />
        </label>
        <label>
          {t("to")}
          <input type="datetime-local" value={isoToLocal(draft.to)} onChange={(e) => set("to", localToIso(e.target.value) ?? "")} />
        </label>
        <div className="filter-actions">
          <button type="submit">{t("search")}</button>
          <button type="button" className="quiet" onClick={() => navigate("/transactions?")}>
            {t("clear")}
          </button>
          <button type="button" className="quiet" onClick={() => window.localStorage.setItem(savedKey(userId), JSON.stringify(savable(applied)))}>
            {t("saveFilter")}
          </button>
        </div>
      </form>

      {restored && <p className="note">{t("savedFilter")}</p>}
      {masked && <p className="note">{t("masked")}</p>}
      {state === "denied" && <NotPermittedNote />}
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      )}

      <div className="list-tools">
        <details className="column-chooser">
          <summary>{t("tx.columns")}</summary>
          <fieldset>
            <legend className="visually-hidden">{t("tx.columns")}</legend>
            {COLUMNS.map((c) => (
              <label key={c} className="check">
                <input type="checkbox" checked={columns.includes(c)} onChange={() => flip(c)} /> {label(c)}
              </label>
            ))}
          </fieldset>
        </details>
        {me && mayExport && <ExportList key={search.toString()} me={me} filters={applied as Record<string, string>} columns={fileColumns} />}
      </div>

      <div className="split">
        <div className="results" aria-busy={state === "loading"}>
          {state === "idle" && rows.length === 0 ? (
            <p className="empty">{t("noResults")}</p>
          ) : (
            <table className="data">
              <thead>
                <tr>
                  <th scope="col">{t("paymentId")}</th>
                  {columns.map((c) => (
                    <th key={c} scope="col" className={c === "amount" ? "num" : undefined} aria-sort={c === "amount" || c === "created_at" ? ariaSort(c) : undefined}>
                      {c === "amount" ? sortButton("amount", "amount") : c === "created_at" ? sortButton("created_at", "created") : label(c)}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {sorted.map((p) => (
                  <tr key={p.id} className={p.id === paymentId ? "selected" : undefined}>
                    <td>
                      <a
                        href={withQuery(`/transactions/${p.id}`, applied)}
                        onClick={(e) => {
                          e.preventDefault();
                          navigate(withQuery(`/transactions/${p.id}`, applied));
                        }}
                        aria-current={p.id === paymentId ? "page" : undefined}
                      >
                        {p.id}
                      </a>
                    </td>
                    {columns.map((c) => (
                      <td key={c} className={c === "amount" ? "num" : undefined}>
                        {cell(p, c)}
                      </td>
                    ))}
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
        {paymentId && <Detail id={paymentId} back={withQuery("/transactions", applied)} customers={customers} me={me} />}
      </div>
    </div>
  );
}

function NotPermittedNote() {
  const { t } = useI18n();
  return (
    <div className="denied" role="alert">
      <h2>{t("notPermitted")}</h2>
      <p>{t("notPermittedHelp")}</p>
    </div>
  );
}

function Detail({ id, back, customers, me }: { id: string; back: string; customers: boolean; me?: Me }) {
  const { t, locale } = useI18n();
  const [p, setP] = useState<PaymentDetail | null>(null);
  const [events, setEvents] = useState<JourneyEvent[]>([]);
  const [error, setError] = useState<"denied" | "missing" | "failed" | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    setP(null);
    setError(null);
    Promise.all([
      getJson<PaymentDetail>(`/api/payments/${encodeURIComponent(id)}`, undefined, ctl.signal),
      getJson<Page<JourneyEvent>>(`/api/payments/${encodeURIComponent(id)}/journey`, undefined, ctl.signal).catch(() => ({ items: [] })),
    ])
      .then(([detail, journey]) => {
        setP(detail);
        setEvents(journey.items);
      })
      .catch((e: Error) => {
        if (e.name === "AbortError") return;
        setError(e instanceof ApiError ? (e.status === 403 ? "denied" : e.status === 404 ? "missing" : "failed") : "failed");
      });
    return () => ctl.abort();
  }, [id]);

  const close = (
    <a
      className="close"
      href={back}
      onClick={(e) => {
        e.preventDefault();
        navigate(back);
      }}
    >
      {t("close")}
    </a>
  );

  if (error === "denied") return <aside className="detail">{close}<NotPermittedNote /></aside>;
  if (error) return <aside className="detail">{close}<p className="notice">{error === "missing" ? t("noResults") : t("failed")}</p></aside>;
  if (!p) return <aside className="detail" aria-busy="true">{t("loading")}</aside>;

  const amount = formatAmount(p.amount, p.currency, locale);
  const fields: [Key, string | undefined][] = [
    ["endToEnd", p.end_to_end_id],
    ["status", p.status],
    ["amount", amount],
    ["merchant", p.merchant_id],
    ["terminal", p.terminal_id],
    ["funding", p.funding_source_type],
    ["reason", p.reason_code],
    ["station", p.station ? t(`station.${p.station}` as Key) : undefined],
    ["riskBand", p.risk_band],
    ["created", dateTime(p.created_at, locale, true)],
  ];
  return (
    <aside className="detail" aria-labelledby="detail-title">
      <div className="section-head">
        <h2 id="detail-title">
          {t("detail")} <span className="id">{p.id}</span>
        </h2>
        {close}
      </div>
      {p.masked && <p className="note">{t("masked")}</p>}
      <dl className="fields">
        {fields
          .filter(([, v]) => v !== undefined && v !== "")
          .map(([k, v]) => (
            <div key={k}>
              <dt>{t(k)}</dt>
              <dd>
                <bdi>{v}</bdi>
              </dd>
            </div>
          ))}
      </dl>
      {customers && p.customer_fpid && (
        <p>
          {/* CU-05: by the payment, so a masked reader reaches the customer without the FPID. */}
          <a
            href={`/customers/${encodeURIComponent(p.id)}`}
            onClick={(e) => {
              e.preventDefault();
              navigate(`/customers/${encodeURIComponent(p.id)}`);
            }}
          >
            {t("cu.openCustomer")}
          </a>
        </p>
      )}
      <PaymentLinks payment={p} />
      {me && p.allowed_actions?.includes("open_dispute") && <OpenDispute key={p.id} me={me} payment={p} />}
      <RiskPanel paymentId={p.id} />
      {me && <PaymentNotes key={`notes-${p.id}`} me={me} paymentId={p.id} />}
      <JourneyReplay paymentId={p.id} amountLabel={amount} events={events} reasonCode={p.reason_code} />
      <h3>{t("history")}</h3>
      <ol className="history">
        {events.map((e) => (
          <li key={e.id}>
            <time dateTime={e.occurred_at}>{dateTime(e.occurred_at, locale, true)}</time>
            <span>{e.status}</span>
            <span className="muted">
              {e.type}, {t(`station.${e.station}` as Key)}
            </span>
          </li>
        ))}
      </ol>
      {/* The trail goes with the journey in the bank's permission matrix (TX-05). */}
      {me?.modules.includes("live_monitor") && <MessageTrail paymentId={p.id} />}
      <SignatureEvidence paymentId={p.id} />
    </aside>
  );
}
