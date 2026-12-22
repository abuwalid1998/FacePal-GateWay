// Exceptions (BRD "Problem resolution", RS-02 to RS-08, ADR-0028): the queue with service-level
// countdowns, an exception's facts and history, the fixes the BFF allowed for it, and the
// approvals inbox where a checker decides what another person started (RS-05).
import { useCallback, useEffect, useMemo, useState, type FormEvent } from "react";
import { ApiError, getJson, newKey, postJson, withQuery, type Me, type Page } from "../api";
import { dateTime, shortTime } from "../format";
import {
  ACTIVE,
  BULK_LIMIT,
  EX_STATUSES,
  EX_TYPES,
  FIX_FIELDS,
  RECALL_REASONS,
  canSelect,
  due,
  dueText,
  fixAction,
  fixesFor,
  proposal,
  ready,
  type ActionView,
  type ExceptionItem,
  type Fix,
} from "../exceptions";
import { DISPUTE_OUTCOMES, outcomeNeeded } from "../disputes";
import { useI18n, type Key } from "../i18n";
import { formatAmount } from "../money";
import { navigate, useLocation } from "../router";
import { Reconciliation } from "./Reconciliation";

const TICK_MS = 30_000;

/** A clock for countdowns, moved on every 30 seconds. */
function useNow() {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const id = window.setInterval(() => setNow(Date.now()), TICK_MS);
    return () => window.clearInterval(id);
  }, []);
  return now;
}

const go = (href: string) => (e: { preventDefault(): void }) => {
  e.preventDefault();
  navigate(href);
};

export function Exceptions({ me, path }: { me: Me; path: string }) {
  const { t } = useI18n();
  const sub = path.split("/")[2];
  const inbox = sub === "approvals";
  const recon = sub === "reconciliation";
  return (
    <div className={`page exceptions${sub && !inbox && !recon ? " with-detail" : ""}`}>
      <header className="page-head">
        <h1>{t("module.exceptions")}</h1>
        <nav className="views" aria-label={t("ex.views")}>
          <a href="/exceptions" aria-current={inbox || recon ? undefined : "page"} onClick={go("/exceptions")}>
            {t("ex.queue")}
          </a>
          <a href="/exceptions/approvals" aria-current={inbox ? "page" : undefined} onClick={go("/exceptions/approvals")}>
            {t("ex.approvals")}
          </a>
          <a href="/exceptions/reconciliation" aria-current={recon ? "page" : undefined} onClick={go("/exceptions/reconciliation")}>
            {t("ex.reconciliation")}
          </a>
        </nav>
      </header>
      {inbox ? <Approvals me={me} /> : recon ? <Reconciliation /> : <Queue me={me} selected={sub ? decodeURIComponent(sub) : undefined} />}
    </div>
  );
}

function Queue({ me, selected }: { me: Me; selected?: string }) {
  const { t, locale } = useI18n();
  const { search } = useLocation();
  const type = search.get("type") ?? "";
  const status = search.get("status") ?? "";
  const [items, setItems] = useState<ExceptionItem[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [state, setState] = useState<"idle" | "loading" | "failed" | "denied">("loading");
  const [reloads, setReloads] = useState(0);
  const now = useNow();
  const query = useMemo(() => ({ type: type || undefined, status: status === "ALL" ? EX_STATUSES.join(",") : status || ACTIVE }), [type, status]);

  useEffect(() => {
    const ctl = new AbortController();
    setState("loading");
    getJson<Page<ExceptionItem>>("/api/exceptions", { ...query, limit: "50" }, ctl.signal)
      .then((p) => {
        setItems(p.items);
        setCursor(p.next_cursor ?? null);
        setState("idle");
      })
      .catch((e: Error) => {
        if (e.name === "AbortError") return;
        setState(e instanceof ApiError && e.status === 403 ? "denied" : "failed");
      });
    return () => ctl.abort();
  }, [query, reloads]);

  const more = async () => {
    if (!cursor) return;
    const p = await getJson<Page<ExceptionItem>>("/api/exceptions", { ...query, limit: "50", cursor });
    setItems((r) => [...r, ...p.items]);
    setCursor(p.next_cursor ?? null);
  };

  const filters = { type: type || undefined, status: status || undefined };
  const link = (id?: string) => withQuery(id ? `/exceptions/${encodeURIComponent(id)}` : "/exceptions", filters);
  const setFilter = (k: "type" | "status", v: string) => navigate(withQuery("/exceptions", { ...filters, [k]: v || undefined }));
  const breached = items.filter((e) => due(e.due_at, now).breached).length;
  const item = items.find((e) => e.id === selected);

  return (
    <>
      <div className="filters ex-filters">
        <label>
          {t("ex.type")}
          <select value={type} onChange={(e) => setFilter("type", e.target.value)}>
            <option value="">{t("ex.anyType")}</option>
            {EX_TYPES.map((x) => (
              <option key={x} value={x}>
                {x} {t(`ex.${x}` as Key)}
              </option>
            ))}
          </select>
        </label>
        <label>
          {t("status")}
          <select value={status} onChange={(e) => setFilter("status", e.target.value)}>
            <option value="">{t("ex.active")}</option>
            {EX_STATUSES.map((s) => (
              <option key={s} value={s}>
                {t(`exs.${s}` as Key)}
              </option>
            ))}
            <option value="ALL">{t("anyStatus")}</option>
          </select>
        </label>
        {state === "idle" && items.length > 0 && (
          <p className="ex-tally" aria-live="polite">
            {t("ex.tally", { n: items.length })}
            {breached > 0 && <strong className="overdue"> {t("ex.breachedCount", { n: breached })}</strong>}
          </p>
        )}
      </div>

      {state === "denied" && (
        <div className="denied" role="alert">
          <h2>{t("notPermitted")}</h2>
          <p>{t("notPermittedHelp")}</p>
        </div>
      )}
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}{" "}
          <button type="button" className="link" onClick={() => setReloads((n) => n + 1)}>
            {t("retry")}
          </button>
        </p>
      )}

      <div className="split">
        <div className="results" aria-busy={state === "loading"}>
          {state === "idle" && items.length === 0 ? (
            <p className="empty">{t("ex.empty")}</p>
          ) : (
            <table className="data">
              <thead>
                <tr>
                  <th scope="col">{t("ex.type")}</th>
                  <th scope="col">{t("ex.due")}</th>
                  <th scope="col">{t("status")}</th>
                  <th scope="col" className="num">
                    {t("amount")}
                  </th>
                  <th scope="col">{t("ex.owner")}</th>
                  <th scope="col">{t("paymentId")}</th>
                </tr>
              </thead>
              <tbody>
                {items.map((e) => {
                  const d = due(e.due_at, now);
                  return (
                    <tr key={e.id} className={[e.id === selected ? "selected" : "", d.breached ? "breached" : ""].join(" ").trim() || undefined}>
                      <td>
                        <a href={link(e.id)} onClick={go(link(e.id))} aria-current={e.id === selected ? "page" : undefined}>
                          <span className="ex-code">{e.type}</span> {t(`ex.${e.type}` as Key)}
                        </a>
                      </td>
                      <td className={d.breached ? "overdue nowrap" : "nowrap"}>{dueText(t, e.due_at, now)}</td>
                      <td>{t(`exs.${e.status}` as Key)}</td>
                      <td className="num">{e.amount && e.currency ? <bdi>{formatAmount(e.amount, e.currency, locale)}</bdi> : ""}</td>
                      <td>{e.owner ? <bdi>{e.owner === me.user_id ? t("ex.you") : e.owner}</bdi> : <span className="muted">{t("ex.nobody")}</span>}</td>
                      <td>
                        <bdi className="id">{e.payment_id}</bdi>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          )}
          {cursor && (
            <button type="button" className="quiet more" onClick={() => void more()}>
              {t("more")}
            </button>
          )}
        </div>
        {selected &&
          (item ? (
            <Detail key={item.id} e={item} me={me} now={now} back={link()} changed={() => setReloads((n) => n + 1)} />
          ) : state === "idle" ? (
            <aside className="detail">
              <a className="close" href={link()} onClick={go(link())}>
                {t("close")}
              </a>
              <p className="notice">{t("ex.notInList")}</p>
            </aside>
          ) : null)}
      </div>
    </>
  );
}

function Detail({ e, me, now, back, changed }: { e: ExceptionItem; me: Me; now: number; back: string; changed: () => void }) {
  const { t, locale, dir } = useI18n();
  const arrow = dir === "rtl" ? " ← " : " → ";
  const [open, setOpen] = useState<Fix | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);
  const fixes = fixesFor(e, me.user_id);
  const d = due(e.due_at, now);
  const facts: [Key, React.ReactNode][] = [
    ["status", t(`exs.${e.status}` as Key)],
    ["ex.due", <span className={d.breached ? "overdue" : undefined}>{dueText(t, e.due_at, now)}</span>],
    ["ex.owner", e.owner ? (e.owner === me.user_id ? t("ex.you") : e.owner) : t("ex.nobody")],
    ["paymentId", e.payment_id],
    ["amount", e.amount && e.currency ? formatAmount(e.amount, e.currency, locale) : undefined],
    ["ex.paymentStatus", e.payment_status],
    ["reason", e.payment_reason_code ?? e.reason],
    ["ex.raised", e.raised_at ? dateTime(e.raised_at, locale, true) : undefined],
    // EX-08 (ADR-0063): what the customer reported, and how the case ended.
    ["dsp.fact", e.dispute ? t("dsp.kindChannel", { kind: t(`dk.${e.dispute.kind}` as Key), channel: t(`dc.${e.dispute.channel}` as Key) }) : undefined],
    ["dsp.schemeFact", e.dispute?.scheme_reference],
    ["dsp.outcome", e.dispute?.outcome ? t(`do.${e.dispute.outcome}` as Key) : undefined],
  ];
  const paymentLink = `/transactions/${encodeURIComponent(e.payment_id)}`;

  return (
    <aside className="detail" aria-labelledby="ex-title">
      <div className="section-head">
        <h2 id="ex-title">
          <span className="ex-code">{e.type}</span> {t(`ex.${e.type}` as Key)}
        </h2>
        <a className="close" href={back} onClick={go(back)}>
          {t("close")}
        </a>
      </div>
      <dl className="fields">
        {facts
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
      <p>
        <a href={paymentLink} onClick={go(paymentLink)}>
          {t("ex.openPayment")}
        </a>
      </p>

      <h3>{t("ex.fixes")}</h3>
      {outcome && (
        <p className="outcome" role="status">
          {outcome}
        </p>
      )}
      {fixes.length === 0 ? (
        <p className="muted">{t("ex.noFixes")}</p>
      ) : open ? (
        <FixForm
          fix={open}
          e={e}
          me={me}
          done={(msg) => {
            setOpen(null);
            setOutcome(msg);
            changed();
          }}
          cancel={() => setOpen(null)}
        />
      ) : (
        <div className="fix-buttons">
          {fixes.map((f) => (
            <button key={f} type="button" className={f === "write_off_exception" ? "quiet danger" : "quiet"} onClick={() => (setOutcome(null), setOpen(f))}>
              {t(`fix.${f}` as Key)}
            </button>
          ))}
        </div>
      )}

      <h3>{t("history")}</h3>
      {(e.history ?? []).length === 0 ? (
        <p className="muted">{t("ex.noHistory")}</p>
      ) : (
        <ol className="history">
          {(e.history ?? []).map((h, i) => (
            <li key={i}>
              <time dateTime={h.at}>{dateTime(h.at, locale, true)}</time>
              <span>
                {h.before_status ? `${t(`exs.${h.before_status}` as Key)}${arrow}` : ""}
                {t(`exs.${h.after_status}` as Key)}
                {h.fix ? `, ${t(`fixkind.${h.fix}` as Key)}` : ""}
              </span>
              <span className="muted">
                {[h.actor, h.checker ? t("ex.checkedBy", { who: h.checker }) : "", h.owner ? t("ex.ownerIs", { who: h.owner }) : ""].filter(Boolean).join(", ")}
                {h.reason ? <q>{h.reason}</q> : null}
              </span>
            </li>
          ))}
        </ol>
      )}
    </aside>
  );
}

function FixForm({ fix, e, me, done, cancel }: { fix: Fix; e: ExceptionItem; me: Me; done: (msg: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const fields = FIX_FIELDS[fixAction(fix)] ?? [];
  const [form, setForm] = useState({ reason: "", reason_code: "", outcome: "", amount: fields.includes("amount") ? (e.amount ?? "") : undefined } as {
    reason: string;
    reason_code: string;
    outcome: string;
    amount?: string;
  });
  const needsOutcome = outcomeNeeded(fix, e);
  const [key] = useState(newKey);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [tried, setTried] = useState(false);

  const submit = async (ev: FormEvent) => {
    ev.preventDefault();
    setTried(true);
    if (!ready(fix, form, e)) return;
    setBusy(true);
    setError(null);
    try {
      const a = await postJson<ActionView>("/api/actions", me.csrf_token, proposal(fix, e, me.user_id, form), key);
      done(
        a.status === "PENDING"
          ? t("ex.sentForApproval", { who: a.checkers.join(", ") })
          : a.status === "FAILED"
            ? t("ex.gatewayRefused", { code: a.result_code ?? "" })
            : t("ex.applied"),
      );
    } catch (err) {
      setError(t("ex.refused", { code: err instanceof ApiError ? err.code : "NETWORK" }));
      setBusy(false);
    }
  };

  const reasonMissing = tried && !form.reason.trim();
  const outcomeMissing = tried && needsOutcome && !form.outcome;
  return (
    <form className="fix-form" onSubmit={(ev) => void submit(ev)} noValidate aria-labelledby="fix-title">
      <h4 id="fix-title">{t(`fix.${fix}` as Key)}</h4>
      {fields.includes("reason_code") && (
        <label>
          {t("ex.recallReason")}
          <select required value={form.reason_code} onChange={(ev) => setForm((f) => ({ ...f, reason_code: ev.target.value }))}>
            <option value="">{t("ex.choose")}</option>
            {RECALL_REASONS.map((r) => (
              <option key={r} value={r}>
                {r} {t(`recall.${r}` as Key)}
              </option>
            ))}
          </select>
        </label>
      )}
      {fields.includes("amount") && (
        <label>
          {t("ex.refundAmount", { currency: e.currency ?? "ILS" })}
          <input inputMode="decimal" required value={form.amount ?? ""} pattern="^(0|[1-9][0-9]{0,14})\.[0-9]{2}$" onChange={(ev) => setForm((f) => ({ ...f, amount: ev.target.value.trim() }))} />
        </label>
      )}
      {needsOutcome && (
        <label>
          {t("dsp.outcome")}
          <select
            required
            value={form.outcome}
            aria-invalid={outcomeMissing || undefined}
            aria-describedby={outcomeMissing ? "outcome-error" : undefined}
            onChange={(ev) => setForm((f) => ({ ...f, outcome: ev.target.value }))}
          >
            <option value="">{t("ex.choose")}</option>
            {DISPUTE_OUTCOMES.map((o) => (
              <option key={o} value={o}>
                {t(`do.${o}` as Key)}
              </option>
            ))}
          </select>
        </label>
      )}
      {outcomeMissing && (
        <p id="outcome-error" className="field-error">
          {t("dsp.outcomeRequired")}
        </p>
      )}
      <label>
        {t("ex.reason")}
        <textarea
          required
          maxLength={500}
          rows={3}
          value={form.reason}
          aria-invalid={reasonMissing || undefined}
          aria-describedby={reasonMissing ? "reason-error" : undefined}
          onChange={(ev) => setForm((f) => ({ ...f, reason: ev.target.value }))}
        />
      </label>
      {reasonMissing && (
        <p id="reason-error" className="field-error">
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
          {t("ex.send")}
        </button>
        <button type="button" className="quiet" onClick={cancel}>
          {t("ex.cancel")}
        </button>
      </div>
    </form>
  );
}

function Approvals({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const [items, setItems] = useState<ActionView[]>([]);
  const [state, setState] = useState<"idle" | "loading" | "failed">("loading");
  const [selected, setSelected] = useState<ActionView[]>([]);
  const [noting, setNoting] = useState<{ id: string; verdict: "reject" | "return" } | null>(null);
  const [message, setMessage] = useState<string | null>(null);

  const load = useCallback(async () => {
    try {
      setItems(await getJson<ActionView[]>("/api/actions", { status: "PENDING" }));
      setState("idle");
    } catch {
      setState("failed");
    }
  }, []);
  useEffect(() => void load(), [load]);

  const mine = items.filter((a) => a.maker_id === me.user_id);
  const decide = items.filter((a) => a.may_decide);

  /** Runs a decision, says how it went, and reloads the inbox. `fn` may give its own message. */
  const act = async (fn: () => Promise<unknown>, ok: string) => {
    setMessage(null);
    try {
      const said = await fn();
      setMessage(typeof said === "string" ? said : ok);
    } catch (e) {
      setMessage(t("ex.refused", { code: e instanceof ApiError ? e.code : "NETWORK" }));
    }
    setSelected([]);
    setNoting(null);
    await load();
  };

  const approve = (a: ActionView) => act(() => postJson(`/api/actions/${encodeURIComponent(a.id)}/approve`, me.csrf_token, {}), t("ex.approved", { n: 1 }));
  const approveSelected = () =>
    act(async () => {
      const r = await postJson<{ id: string; status?: string | null; code?: string | null }[]>("/api/actions/approve-bulk", me.csrf_token, { ids: selected.map((s) => s.id) });
      const failed = r.filter((x) => x.code).length;
      return failed > 0 ? t("ex.someFailed", { done: r.length - failed, n: failed }) : undefined;
    }, t("ex.approved", { n: selected.length }));
  const toggle = (a: ActionView) => setSelected((s) => (s.some((x) => x.id === a.id) ? s.filter((x) => x.id !== a.id) : [...s, a]));

  /** The request in words: what it targets and the parameters a checker must see (amounts formatted). */
  const summary = (a: ActionView) => {
    const p = a.params ?? {};
    const parts = [a.target];
    if (typeof p.amount === "string") parts.push(formatAmount(p.amount, String(p.currency ?? "ILS"), locale));
    if (typeof p.reason_code === "string") parts.push(`${p.reason_code} ${t(`recall.${p.reason_code}` as Key)}`);
    if (typeof p.status === "string") parts.push(t(`exs.${p.status}` as Key));
    if (typeof p.owner === "string") parts.push(t("ex.ownerIs", { who: p.owner }));
    // BR-11: the checker sees which list leaves the bank, not only that one does.
    if (a.action === "export_data") {
      const list = Object.entries((p.filters ?? {}) as Record<string, string>).map(([k, v]) => `${k}=${v}`);
      parts.push(...list, ...(Array.isArray(p.columns) ? [p.columns.join(" ")] : []));
    }
    return parts.join(", ");
  };

  return (
    <>
      {message && (
        <p className="outcome" role="status">
          {message}
        </p>
      )}
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}{" "}
          <button type="button" className="link" onClick={() => void load()}>
            {t("retry")}
          </button>
        </p>
      )}
      <section aria-labelledby="decide-title" aria-busy={state === "loading"}>
        <div className="section-head">
          <h2 id="decide-title">{t("ex.forYou")}</h2>
          {decide.length > 0 && (
            <button type="button" disabled={selected.length === 0} onClick={() => void approveSelected()}>
              {t("ex.approveSelected", { n: selected.length })}
            </button>
          )}
        </div>
        {decide.length > 0 && <p className="note">{t("ex.bulkRule", { n: BULK_LIMIT })}</p>}
        {state === "idle" && decide.length === 0 ? (
          <p className="empty">{t("ex.nothingToDecide")}</p>
        ) : (
          <ul className="inbox">
            {decide.map((a) => {
              const checked = selected.some((s) => s.id === a.id);
              const name = t(`act.${a.action}` as Key);
              return (
                <li key={a.id} className={a.moves_money ? "moves-money" : undefined}>
                  <input type="checkbox" checked={checked} disabled={!canSelect(selected, a)} onChange={() => toggle(a)} aria-label={t("ex.select", { what: name, id: a.target })} />
                  <div className="inbox-what">
                    <p className="inbox-name">
                      {name}
                      {a.moves_money && <span className="tag">{t("ex.movesMoney")}</span>}
                    </p>
                    <p>
                      <bdi>{summary(a)}</bdi>
                    </p>
                    <p className="muted">
                      {t("ex.askedBy", { who: a.maker_id, role: a.maker_role, time: shortTime(a.created_at, locale) })}
                      {a.expires_at ? `. ${t("ex.expires", { time: dateTime(a.expires_at, locale, true) })}` : ""}
                    </p>
                    <p className="inbox-reason">
                      <q>{a.reason}</q>
                    </p>
                    {noting?.id === a.id && (
                      <NoteForm
                        verdict={noting.verdict}
                        submit={(note) =>
                          void act(() => postJson(`/api/actions/${encodeURIComponent(a.id)}/${noting.verdict}`, me.csrf_token, { note }), t(noting.verdict === "reject" ? "ex.rejectedOne" : "ex.returnedOne"))
                        }
                        cancel={() => setNoting(null)}
                      />
                    )}
                  </div>
                  {noting?.id !== a.id && (
                    <div className="inbox-buttons">
                      <button type="button" onClick={() => void approve(a)}>
                        {t("ex.approve")}
                      </button>
                      <button type="button" className="quiet" onClick={() => setNoting({ id: a.id, verdict: "return" })}>
                        {t("ex.sendBack")}
                      </button>
                      <button type="button" className="quiet danger" onClick={() => setNoting({ id: a.id, verdict: "reject" })}>
                        {t("ex.reject")}
                      </button>
                    </div>
                  )}
                </li>
              );
            })}
          </ul>
        )}
      </section>
      <section aria-labelledby="mine-title">
        <h2 id="mine-title">{t("ex.yours")}</h2>
        {mine.length === 0 ? (
          <p className="empty">{t("ex.nothingWaiting")}</p>
        ) : (
          <ul className="inbox">
            {mine.map((a) => (
              <li key={a.id}>
                <div className="inbox-what">
                  <p className="inbox-name">{t(`act.${a.action}` as Key)}</p>
                  <p>
                    <bdi>{summary(a)}</bdi>
                  </p>
                  <p className="muted">{t("ex.waitingFor", { who: a.checkers.join(", ") })}</p>
                </div>
                <div className="inbox-buttons">
                  <button type="button" className="quiet" onClick={() => void act(() => postJson(`/api/actions/${encodeURIComponent(a.id)}/cancel`, me.csrf_token, {}), t("ex.cancelledOne"))}>
                    {t("ex.withdraw")}
                  </button>
                </div>
              </li>
            ))}
          </ul>
        )}
      </section>
    </>
  );
}

function NoteForm({ verdict, submit, cancel }: { verdict: "reject" | "return"; submit: (note: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const [note, setNote] = useState("");
  const [tried, setTried] = useState(false);
  const missing = tried && !note.trim();
  return (
    <form
      className="fix-form"
      noValidate
      onSubmit={(ev) => {
        ev.preventDefault();
        setTried(true);
        if (note.trim()) submit(note.trim());
      }}
    >
      <label>
        {t(verdict === "reject" ? "ex.rejectNote" : "ex.returnNote")}
        <textarea required maxLength={500} rows={2} value={note} aria-invalid={missing || undefined} onChange={(e) => setNote(e.target.value)} />
      </label>
      {missing && <p className="field-error">{t("ex.noteRequired")}</p>}
      <div className="filter-actions">
        <button type="submit">{t(verdict === "reject" ? "ex.reject" : "ex.sendBack")}</button>
        <button type="button" className="quiet" onClick={cancel}>
          {t("ex.cancel")}
        </button>
      </div>
    </form>
  );
}
