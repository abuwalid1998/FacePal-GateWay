// Fraud centre cases (FD-04 to FD-06, FD-10), watchlists (FD-07) and rules (FD-08). A case is a
// timeline the risk engine keeps; evidence is the bank's document reference and its SHA-256,
// never a file. Masked identifiers are shown but never offered as targets.
import { useEffect, useState, type FormEvent } from "react";
import { ApiError, getJson, type Me } from "../api";
import { ActionForm } from "../components/ActionForm";
import { dateTime, localToIso, shortTime } from "../format";
import {
  CASE_STATUSES,
  CLOSING_REASONS,
  FRAUD_REASONS,
  SHA256,
  VALUE,
  WATCH_KINDS,
  closedCase,
  expired,
  masked,
  proposalProblem,
  reasonText,
  sendable,
  type CaseEntry,
  type FraudCase,
  type FraudPage,
  type Rule,
  type WatchEntry,
  type WatchKind,
} from "../fraud";
import { useI18n, type Key } from "../i18n";
import { formatAmount } from "../money";
import { navigate, useLocation } from "../router";
import { CaseLink, Denied, PaymentLink, go, stateOf, useNow, type Load } from "./Fraud";

export function Cases({ me, selected }: { me: Me; selected?: string }) {
  const { t, locale } = useI18n();
  const { search } = useLocation();
  const status = search.get("status") ?? "";
  const [page, setPage] = useState<FraudPage<FraudCase>>({ items: [] });
  const [state, setState] = useState<Load>("loading");
  const [reloads, setReloads] = useState(0);
  const [creating, setCreating] = useState(false);
  const [outcome, setOutcome] = useState<string | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<FraudPage<FraudCase>>("/api/fraud/cases", { status: status || undefined, limit: "50" }, ctl.signal)
      .then((p) => {
        setPage(p);
        setState("idle");
      })
      .catch((e: unknown) => !ctl.signal.aborted && setState(stateOf(e)));
    return () => ctl.abort();
  }, [status, reloads]);

  if (state === "denied") return <Denied />;
  const mayCreate = (page.allowed_actions ?? []).includes("create_fraud_case");
  return (
    <>
      <div className="fd-toolbar">
        <label>
          {t("status")}
          <select value={status} onChange={(e) => navigate(`/fraud/cases${e.target.value ? `?status=${e.target.value}` : ""}`)}>
            <option value="">{t("anyStatus")}</option>
            {CASE_STATUSES.map((s) => (
              <option key={s} value={s}>
                {t(`fdc.${s}` as Key)}
              </option>
            ))}
          </select>
        </label>
        {mayCreate && !creating && (
          <button type="button" onClick={() => setCreating(true)}>
            {t("fd.newCase")}
          </button>
        )}
      </div>
      {outcome && (
        <p className="outcome" role="status">
          {outcome}
        </p>
      )}
      {creating && (
        <NewCase
          me={me}
          cancel={() => setCreating(false)}
          done={(msg) => {
            setOutcome(msg);
            setCreating(false);
            setReloads((n) => n + 1);
          }}
        />
      )}
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      )}
      <div className="split">
        <div className="results" aria-busy={state === "loading"}>
          {state === "idle" && page.items.length === 0 ? (
            <p className="empty">{t("fd.noCases")}</p>
          ) : (
            <table className="data">
              <thead>
                <tr>
                  <th scope="col">{t("fd.case")}</th>
                  <th scope="col">{t("fd.caseTitle")}</th>
                  <th scope="col">{t("status")}</th>
                  <th scope="col" className="num">
                    {t("fd.payments")}
                  </th>
                  <th scope="col" className="num">
                    {t("fd.openTasks")}
                  </th>
                  <th scope="col">{t("fd.updated")}</th>
                </tr>
              </thead>
              <tbody>
                {page.items.map((c) => (
                  <tr key={c.id} className={c.id === selected ? "selected" : undefined}>
                    <td>
                      <CaseLink id={c.id} />
                    </td>
                    <td>{c.title ?? ""}</td>
                    <td>
                      <CaseStatus c={c} />
                    </td>
                    <td className="num">{c.payment_ids?.length ?? 0}</td>
                    <td className="num">{c.open_tasks ?? 0}</td>
                    <td>{c.updated_at ? <bdi dir="ltr">{shortTime(c.updated_at, locale)}</bdi> : ""}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
        {selected && <CaseDetail key={selected} me={me} id={selected} changed={() => setReloads((n) => n + 1)} />}
      </div>
    </>
  );
}

function CaseStatus({ c }: { c: FraudCase }) {
  const { t } = useI18n();
  return (
    <span className={`fd-case fdc-${c.status}`}>
      <span aria-hidden="true">{closedCase(c) ? (c.status === "CONFIRMED_FRAUD" ? "◆" : "✓") : "○"}</span> {t(`fdc.${c.status}` as Key)}
    </span>
  );
}

const ID = /^[A-Za-z0-9._:-]{1,80}$/;

function NewCase({ me, done, cancel }: { me: Me; done: (msg: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const [payment, setPayment] = useState("");
  const [title, setTitle] = useState("");
  const ok = ID.test(payment.trim());
  return (
    <ActionForm
      me={me}
      action="create_fraud_case"
      target={payment.trim()}
      params={ok ? (title.trim() ? { title: title.trim() } : {}) : null}
      title={t("fd.newCase")}
      submit={t("fd.openCase")}
      doneText={t("fdd.case")}
      reasonLabel="fd.caseNote"
      cancel={cancel}
      done={done}
    >
      {(tried) => (
        <>
          <label>
            {t("fd.firstPayment")}
            <input value={payment} autoComplete="off" maxLength={80} aria-invalid={(tried && !ok) || undefined} onChange={(e) => setPayment(e.target.value)} />
          </label>
          {tried && !ok && <p className="field-error">{t("fd.paymentRequired")}</p>}
          <label>
            {t("fd.caseTitle")}
            <input value={title} maxLength={120} onChange={(e) => setTitle(e.target.value)} />
          </label>
        </>
      )}
    </ActionForm>
  );
}

type CaseMove = "investigate" | "entry" | "refer" | "close" | "reopen" | "party";

function CaseDetail({ me, id, changed }: { me: Me; id: string; changed: () => void }) {
  const { t, locale } = useI18n();
  const [c, setC] = useState<FraudCase | null>(null);
  const [state, setState] = useState<"loading" | "idle" | "failed" | "missing">("loading");
  const [reloads, setReloads] = useState(0);
  const [move, setMove] = useState<CaseMove | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<FraudCase>(`/api/fraud/cases/${encodeURIComponent(id)}`, undefined, ctl.signal)
      .then((x) => {
        setC(x);
        setState("idle");
      })
      .catch((e: unknown) => !ctl.signal.aborted && setState(e instanceof ApiError && e.status === 404 ? "missing" : "failed"));
    return () => ctl.abort();
  }, [id, reloads]);

  const close = (
    <a className="close" href="/fraud/cases" onClick={go("/fraud/cases")}>
      {t("close")}
    </a>
  );
  const finished = (msg: string) => {
    setOutcome(msg);
    setMove(null);
    setReloads((n) => n + 1);
    changed();
  };
  const allowed = c?.allowed_actions ?? [];
  const moves: [CaseMove, string][] = [];
  if (c) {
    if (c.status === "OPEN" && allowed.includes("update_fraud_case")) moves.push(["investigate", "update_fraud_case"]);
    if (!closedCase(c) && allowed.includes("add_case_entry")) moves.push(["entry", "add_case_entry"]);
    if (allowed.includes("refer_case_to_compliance") && !c.referred_at) moves.push(["refer", "refer_case_to_compliance"]);
    if (allowed.includes("close_case_as_fraud")) moves.push(["close", "close_case_as_fraud"]);
    if (allowed.includes("reopen_case")) moves.push(["reopen", "reopen_case"]);
    if (["block_customer", "request_recall", "suspend_merchant"].some((a) => allowed.includes(a))) moves.push(["party", ""]);
  }
  const tasks = openTasks(c?.entries ?? []);

  return (
    <aside className="detail fd-detail" aria-labelledby="fd-case-title" aria-busy={state === "loading"}>
      <div className="section-head">
        <h2 id="fd-case-title">
          {t("fd.case")} <bdi className="id">{id}</bdi>
        </h2>
        {close}
      </div>
      {state === "missing" && <p className="empty">{t("fd.caseNotFound")}</p>}
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      )}
      {c && (
        <>
          <p className="fd-case-line">
            <CaseStatus c={c} />
            {c.title && <span className="fd-case-name">{c.title}</span>}
          </p>
          <dl className="fields">
            {c.closure_reason && (
              <div>
                <dt>{t("fd.closureReason")}</dt>
                <dd>
                  <span className="ex-code">{c.closure_reason}</span> {reasonText(t, c.closure_reason)}
                </dd>
              </div>
            )}
            {c.approver && (
              <div>
                <dt>{t("fd.approvedBy")}</dt>
                <dd>
                  <bdi>{c.approver}</bdi>
                </dd>
              </div>
            )}
            {c.created_at && (
              <div>
                <dt>{t("created")}</dt>
                <dd>
                  <bdi dir="ltr">{dateTime(c.created_at, locale)}</bdi> {c.created_by && <bdi className="muted">{c.created_by}</bdi>}
                </dd>
              </div>
            )}
            {c.referred_at && (
              <div>
                <dt>{t("fd.referred")}</dt>
                <dd>
                  <bdi dir="ltr">{dateTime(c.referred_at, locale)}</bdi>
                </dd>
              </div>
            )}
          </dl>

          <h3>{t("fd.paymentsN", { n: c.payment_ids?.length ?? 0, max: 500 })}</h3>
          <ul className="fd-ids">
            {(c.payment_ids ?? []).map((p) => (
              <li key={p}>
                <PaymentLink id={p} />
              </li>
            ))}
          </ul>
          <h3>{t("fd.parties")}</h3>
          <dl className="fields fd-parties">
            {(["fpids", "device_ids", "merchant_ids"] as const).map((k) => (
              <div key={k}>
                <dt>{t(`fdpt.${k}` as Key)}</dt>
                <dd>
                  {(c.parties?.[k] ?? []).length === 0 ? (
                    <span className="muted">{t("fd.none")}</span>
                  ) : (
                    (c.parties?.[k] ?? []).map((v) => (
                      <bdi key={v} className="id fd-chip">
                        {v}
                      </bdi>
                    ))
                  )}
                </dd>
              </div>
            ))}
          </dl>

          {tasks.length > 0 && (
            <>
              <h3>{t("fd.openTaskList")}</h3>
              <ul className="fd-tasks">
                {tasks.map((task) => (
                  <li key={task.task_id ?? task.id}>
                    <span>{task.text ?? t("fd.withheld")}</span>
                    {allowed.includes("add_case_entry") && !closedCase(c) && task.task_id && <TaskDone me={me} caseId={c.id} task={task} done={finished} />}
                  </li>
                ))}
              </ul>
            </>
          )}

          <h3>{t("fd.timeline")}</h3>
          <ol className="fd-timeline">
            {(c.entries ?? []).map((e) => (
              <li key={e.id} className={`fde-${e.kind}`}>
                <span className="fd-mark" aria-hidden="true">
                  {ENTRY_MARK[e.kind]}
                </span>
                <div>
                  <p className="fd-entry-head">
                    <strong>{t(`fde.${e.kind}` as Key)}</strong> <bdi dir="ltr">{dateTime(e.at, locale, true)}</bdi> {e.actor && <bdi className="muted">{e.actor}</bdi>}
                  </p>
                  <EntryBody e={e} />
                </div>
              </li>
            ))}
          </ol>

          {outcome && (
            <p className="outcome" role="status">
              {outcome}
            </p>
          )}
          {moves.length > 0 && !move && (
            <div className="fix-buttons" role="group" aria-label={t("fd.caseActions")}>
              {moves.map(([m]) => (
                <button key={m} type="button" className={m === "close" ? "danger" : m === "entry" ? undefined : "quiet"} onClick={() => setMove(m)}>
                  {t(`fdk.${m}` as Key)}
                </button>
              ))}
            </div>
          )}
          {move === "investigate" && (
            <ActionForm
              me={me}
              action="update_fraud_case"
              target={c.id}
              params={{ status: "INVESTIGATING" }}
              title={t("fdk.investigate")}
              submit={t("ex.send")}
              doneText={t("fd.investigating")}
              cancel={() => setMove(null)}
              done={finished}
            />
          )}
          {move === "entry" && <EntryForm me={me} c={c} cancel={() => setMove(null)} done={finished} />}
          {move === "refer" && (
            <ActionForm
              me={me}
              action="refer_case_to_compliance"
              target={c.id}
              params={{}}
              title={t("fdk.refer")}
              submit={t("fd.refer")}
              doneText={t("fd.referredDone", { n: c.payment_ids?.length ?? 0 })}
              cancel={() => setMove(null)}
              done={finished}
            >
              {() => <p className="muted">{t("fd.referHelp")}</p>}
            </ActionForm>
          )}
          {move === "close" && <CloseForm me={me} c={c} cancel={() => setMove(null)} done={finished} />}
          {move === "reopen" && (
            <ActionForm
              me={me}
              action="reopen_case"
              target={c.id}
              params={{}}
              title={t("fdk.reopen")}
              submit={t("fdk.reopen")}
              doneText={t("fd.reopened")}
              cancel={() => setMove(null)}
              done={finished}
            />
          )}
          {move === "party" && <PartyForm me={me} c={c} cancel={() => setMove(null)} done={finished} />}
        </>
      )}
    </aside>
  );
}

const ENTRY_MARK: Record<CaseEntry["kind"], string> = {
  created: "+",
  note: "✎",
  task: "☐",
  task_done: "☑",
  evidence: "§",
  link: "⇄",
  status: "●",
  referral: "→",
};

/** The tasks still open: every task without a later task_done naming it. */
export function openTasks(entries: CaseEntry[]): CaseEntry[] {
  const done = new Set(entries.filter((e) => e.kind === "task_done").map((e) => e.task_id));
  return entries.filter((e) => e.kind === "task" && !e.done && !done.has(e.task_id ?? e.id));
}

function EntryBody({ e }: { e: CaseEntry }) {
  const { t } = useI18n();
  if (e.kind === "evidence" && e.evidence)
    return (
      <p>
        {e.evidence.name} <bdi className="id">{e.evidence.reference}</bdi>{" "}
        <span className="muted">
          SHA-256 <bdi className="id fd-hash">{e.evidence.sha256}</bdi>
        </span>
      </p>
    );
  if (e.kind === "status" && e.status) return <p>{CASE_STATUSES.includes(e.status as never) ? t(`fdc.${e.status}` as Key) : e.status}</p>;
  if (e.kind === "link")
    return (
      <p>
        {(e.payment_ids ?? []).map((p) => (
          <bdi key={p} className="id fd-chip">
            {p}
          </bdi>
        ))}
        {Object.values(e.parties ?? {})
          .flat()
          .map((v) => (
            <bdi key={v} className="id fd-chip">
              {v}
            </bdi>
          ))}
      </p>
    );
  if (e.text) return <p className="fd-entry-text">{e.text}</p>;
  // Notes and task texts may name the customer: the BFF withholds them from masked roles.
  return e.kind === "note" || e.kind === "task" ? <p className="muted">{t("fd.withheld")}</p> : null;
}

function TaskDone({ me, caseId, task, done }: { me: Me; caseId: string; task: CaseEntry; done: (msg: string) => void }) {
  const { t } = useI18n();
  const [open, setOpen] = useState(false);
  if (!open)
    return (
      <button
        type="button"
        className="quiet"
        onClick={() => setOpen(true)}
        aria-label={t("fd.markDoneOf", {
          task: task.text ?? task.task_id ?? "",
        })}
      >
        {t("fd.markDone")}
      </button>
    );
  return (
    <ActionForm
      me={me}
      action="add_case_entry"
      target={caseId}
      params={{ kind: "task_done", task_id: task.task_id }}
      title={t("fd.markDone")}
      submit={t("fd.markDone")}
      doneText={t("fd.taskDone")}
      reasonLabel="fd.howDone"
      cancel={() => setOpen(false)}
      done={done}
    />
  );
}

type EntryKind = "note" | "task" | "evidence" | "link";

function EntryForm({ me, c, done, cancel }: { me: Me; c: FraudCase; done: (msg: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const [kind, setKind] = useState<EntryKind>("note");
  const [name, setName] = useState("");
  const [reference, setReference] = useState("");
  const [sha, setSha] = useState("");
  const [links, setLinks] = useState("");
  const [linkKind, setLinkKind] = useState<"payment_ids" | "fpids" | "device_ids" | "merchant_ids">("payment_ids");

  const ids = links
    .split(/[\s,]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  const room = 500 - (c.payment_ids?.length ?? 0);
  const linkOk = ids.length > 0 && ids.every((v) => VALUE.test(v)) && (linkKind !== "payment_ids" || ids.length <= room);
  const evidenceOk = name.trim() !== "" && reference.trim() !== "" && SHA256.test(sha.trim().toLowerCase());
  const params =
    kind === "note" || kind === "task"
      ? { kind }
      : kind === "evidence"
        ? evidenceOk
          ? {
              kind,
              evidence: {
                name: name.trim(),
                reference: reference.trim(),
                sha256: sha.trim().toLowerCase(),
              },
            }
          : null
        : linkOk
          ? linkKind === "payment_ids"
            ? { kind, payment_ids: ids }
            : { kind, parties: { [linkKind]: ids } }
          : null;
  return (
    <ActionForm
      key={kind}
      me={me}
      action="add_case_entry"
      target={c.id}
      params={params}
      title={t("fdk.entry")}
      submit={t("fd.addEntry")}
      doneText={t("fd.entryAdded")}
      reasonLabel={kind === "note" ? "fd.noteText" : kind === "task" ? "fd.taskText" : "ex.reason"}
      cancel={cancel}
      done={done}
    >
      {(tried) => (
        <>
          <fieldset className="fd-kinds">
            <legend>{t("fd.entryKind")}</legend>
            {(["note", "task", "evidence", "link"] as const).map((k) => (
              <label key={k}>
                <input type="radio" name="fd-entry-kind" value={k} checked={kind === k} onChange={() => setKind(k)} /> {t(`fdek.${k}` as Key)}
              </label>
            ))}
          </fieldset>
          {kind === "evidence" && (
            <>
              <p className="muted">{t("fd.evidenceHelp")}</p>
              <label>
                {t("fd.evidenceName")}
                <input value={name} maxLength={120} onChange={(e) => setName(e.target.value)} aria-invalid={(tried && !name.trim()) || undefined} />
              </label>
              <label>
                {t("fd.evidenceReference")}
                <input
                  value={reference}
                  maxLength={200}
                  autoComplete="off"
                  onChange={(e) => setReference(e.target.value)}
                  aria-invalid={(tried && !reference.trim()) || undefined}
                />
              </label>
              <label>
                {t("fd.evidenceHash")}
                <input
                  value={sha}
                  maxLength={64}
                  autoComplete="off"
                  spellCheck={false}
                  dir="ltr"
                  onChange={(e) => setSha(e.target.value)}
                  aria-invalid={(tried && !SHA256.test(sha.trim().toLowerCase())) || undefined}
                />
              </label>
              {tried && !evidenceOk && <p className="field-error">{t("fd.evidenceRequired")}</p>}
            </>
          )}
          {kind === "link" && (
            <>
              <label>
                {t("fd.linkKind")}
                <select value={linkKind} onChange={(e) => setLinkKind(e.target.value as typeof linkKind)}>
                  {(["payment_ids", "fpids", "device_ids", "merchant_ids"] as const).map((k) => (
                    <option key={k} value={k}>
                      {t(`fdpt.${k}` as Key)}
                    </option>
                  ))}
                </select>
              </label>
              <label>
                {t("fd.linkIds")}
                <textarea rows={2} value={links} spellCheck={false} dir="ltr" onChange={(e) => setLinks(e.target.value)} aria-invalid={(tried && !linkOk) || undefined} />
              </label>
              {tried && !linkOk && <p className="field-error">{linkKind === "payment_ids" && ids.length > room ? t("fd.tooManyPayments", { n: room }) : t("fd.linkRequired")}</p>}
            </>
          )}
        </>
      )}
    </ActionForm>
  );
}

function CloseForm({ me, c, done, cancel }: { me: Me; c: FraudCase; done: (msg: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const [status, setStatus] = useState<"CONFIRMED_FRAUD" | "CLOSED">("CONFIRMED_FRAUD");
  const [code, setCode] = useState("");
  const codes = status === "CONFIRMED_FRAUD" ? FRAUD_REASONS : CLOSING_REASONS;
  return (
    <ActionForm
      key={status}
      me={me}
      action="close_case_as_fraud"
      target={c.id}
      params={code ? { status, closure_reason: code } : null}
      title={t("fdk.close")}
      submit={t("fd.sendClosing")}
      doneText={t("fd.closed")}
      cancel={cancel}
      done={done}
    >
      {(tried) => (
        <>
          <p className="muted">{t("fd.closeHelp")}</p>
          <fieldset className="fd-kinds">
            <legend>{t("fd.outcome")}</legend>
            {(["CONFIRMED_FRAUD", "CLOSED"] as const).map((s) => (
              <label key={s}>
                <input
                  type="radio"
                  name="fd-close-status"
                  value={s}
                  checked={status === s}
                  onChange={() => {
                    setStatus(s);
                    setCode("");
                  }}
                />{" "}
                {t(`fdc.${s}` as Key)}
              </label>
            ))}
          </fieldset>
          <label>
            {t("fd.closureReason")}
            <select value={code} onChange={(e) => setCode(e.target.value)} aria-invalid={(tried && !code) || undefined}>
              <option value="">{t("ex.choose")}</option>
              {codes.map((r) => (
                <option key={r} value={r}>
                  {r.startsWith("FF-") ? `${r} ${reasonText(t, r)}` : reasonText(t, r)}
                </option>
              ))}
            </select>
          </label>
          {tried && !code && <p className="field-error">{t("fd.codeRequired")}</p>}
        </>
      )}
    </ActionForm>
  );
}

const PARTY_ACTIONS = {
  block_customer: "fpids",
  request_recall: "payment_ids",
  suspend_merchant: "merchant_ids",
} as const;
type PartyAction = keyof typeof PARTY_ACTIONS;

/** FD-05: block the customer, recall a payment or suspend a merchant, from the case's own parties. */
function PartyForm({ me, c, done, cancel }: { me: Me; c: FraudCase; done: (msg: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const actions = (Object.keys(PARTY_ACTIONS) as PartyAction[]).filter((a) => c.allowed_actions?.includes(a));
  const [action, setAction] = useState<PartyAction>(actions[0]!);
  const [target, setTarget] = useState("");
  const from = PARTY_ACTIONS[action];
  const targets = (from === "payment_ids" ? (c.payment_ids ?? []) : (c.parties?.[from] ?? [])).filter((v) => !masked(v));
  const params = action === "block_customer" ? { scope: "customer", reason_code: "FRAUD_SUSPECTED" } : action === "request_recall" ? { reason_code: "FRAD" } : {};
  return (
    <ActionForm
      key={action}
      me={me}
      action={action}
      target={target}
      params={target ? params : null}
      title={t("fdk.party")}
      submit={t("ex.send")}
      doneText={t("ex.applied")}
      cancel={cancel}
      done={done}
    >
      {(tried) => (
        <>
          <label>
            {t("fd.partyAction")}
            <select
              value={action}
              onChange={(e) => {
                setAction(e.target.value as PartyAction);
                setTarget("");
              }}
            >
              {actions.map((a) => (
                <option key={a} value={a}>
                  {t(`fdpa.${a}` as Key)}
                </option>
              ))}
            </select>
          </label>
          {targets.length === 0 ? (
            <p className="muted">{t("fd.noTargets")}</p>
          ) : (
            <label>
              {t("fd.partyTarget")}
              <select value={target} onChange={(e) => setTarget(e.target.value)} aria-invalid={(tried && !target) || undefined}>
                <option value="">{t("ex.choose")}</option>
                {targets.map((v) => (
                  <option key={v} value={v}>
                    {v}
                  </option>
                ))}
              </select>
            </label>
          )}
          {tried && !target && targets.length > 0 && <p className="field-error">{t("fd.targetRequired")}</p>}
        </>
      )}
    </ActionForm>
  );
}

export function Watchlists({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const now = useNow(60_000);
  const [entries, setEntries] = useState<WatchEntry[] | null>(null);
  const [draft, setDraft] = useState<WatchEntry[]>([]);
  const [isMasked, setMasked] = useState(false);
  const [allowed, setAllowed] = useState<string[]>([]);
  const [state, setState] = useState<Load>("loading");
  const [reloads, setReloads] = useState(0);
  const [sending, setSending] = useState(false);
  const [outcome, setOutcome] = useState<string | null>(null);
  const [kind, setKind] = useState<WatchKind>("device");
  const [value, setValue] = useState("");
  const [expiry, setExpiry] = useState("");
  const [why, setWhy] = useState("");
  const [addTried, setAddTried] = useState(false);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<{
      entries: WatchEntry[];
      masked?: boolean;
      allowed_actions?: string[];
    }>("/api/fraud/watchlists", undefined, ctl.signal)
      .then((w) => {
        setEntries(w.entries);
        setDraft(w.entries);
        setMasked(w.masked === true);
        setAllowed(w.allowed_actions ?? []);
        setState("idle");
      })
      .catch((e: unknown) => !ctl.signal.aborted && setState(stateOf(e)));
    return () => ctl.abort();
  }, [reloads]);

  if (state === "denied") return <Denied />;
  const may = allowed.includes("update_watchlists");
  const changed = entries !== null && JSON.stringify(draft.map(sendable)) !== JSON.stringify(entries.map(sendable));
  const valueOk = VALUE.test(value.trim()) && !draft.some((e) => e.kind === kind && e.value === value.trim());
  const expiryOk = !expiry || Date.parse(localToIso(expiry) ?? "") > now;
  const add = (ev: FormEvent) => {
    ev.preventDefault();
    setAddTried(true);
    if (!valueOk || !expiryOk) return;
    setDraft((d) => [
      ...d,
      {
        kind,
        value: value.trim(),
        ...(expiry ? { expires_at: localToIso(expiry) ?? undefined } : {}),
        ...(why.trim() ? { reason: why.trim() } : {}),
      },
    ]);
    setValue("");
    setExpiry("");
    setWhy("");
    setAddTried(false);
  };
  return (
    <>
      <p className="muted fd-lede">{t("fd.watchHelp")}</p>
      {isMasked && <p className="note">{t("fd.watchMasked")}</p>}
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
      {WATCH_KINDS.map((k) => {
        const rows = draft.filter((e) => e.kind === k);
        return (
          <section key={k} className="fd-watch" aria-labelledby={`watch-${k}`}>
            <h2 id={`watch-${k}`}>
              {t(`fdw.${k}` as Key)} <span className="muted num">{rows.length}</span>
            </h2>
            {rows.length === 0 ? (
              <p className="empty">{t("fd.watchEmpty")}</p>
            ) : (
              <table className="data">
                <thead>
                  <tr>
                    <th scope="col">{t("fd.watchValue")}</th>
                    <th scope="col">{t("fd.expires")}</th>
                    <th scope="col">{t("fd.watchReason")}</th>
                    <th scope="col">{t("fd.added")}</th>
                    {may && (
                      <th scope="col">
                        <span className="visually-hidden">{t("fd.remove")}</span>
                      </th>
                    )}
                  </tr>
                </thead>
                <tbody>
                  {rows.map((e) => (
                    <tr key={`${e.kind}:${e.value}`} className={expired(e, now) ? "fd-expired" : undefined}>
                      <td>
                        <bdi className="id">{e.value}</bdi>
                      </td>
                      <td>
                        {e.expires_at ? <bdi dir="ltr">{dateTime(e.expires_at, locale)}</bdi> : t("fd.noExpiry")}
                        {expired(e, now) && <span className="muted"> {t("fd.expired")}</span>}
                      </td>
                      <td>{e.reason ?? ""}</td>
                      <td>{e.added_at ? <bdi dir="ltr">{shortTime(e.added_at, locale)}</bdi> : <span className="fd-new">{t("fd.notSent")}</span>}</td>
                      {may && (
                        <td>
                          <button
                            type="button"
                            className="quiet danger"
                            onClick={() => setDraft((d) => d.filter((x) => x !== e))}
                            aria-label={t("fd.removeValue", { value: e.value })}
                          >
                            {t("fd.remove")}
                          </button>
                        </td>
                      )}
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </section>
        );
      })}
      {may && (
        <>
          <form className="filters fd-add" onSubmit={add} noValidate aria-label={t("fd.addEntryTitle")}>
            <label>
              {t("fd.watchKind")}
              <select value={kind} onChange={(e) => setKind(e.target.value as WatchKind)}>
                {WATCH_KINDS.map((k) => (
                  <option key={k} value={k}>
                    {t(`fdw.${k}` as Key)}
                  </option>
                ))}
              </select>
            </label>
            <label>
              {t("fd.watchValue")}
              <input value={value} maxLength={80} autoComplete="off" dir="ltr" onChange={(e) => setValue(e.target.value)} aria-invalid={(addTried && !valueOk) || undefined} />
            </label>
            <label>
              {t("fd.expires")}
              <input type="datetime-local" value={expiry} onChange={(e) => setExpiry(e.target.value)} aria-invalid={(addTried && !expiryOk) || undefined} />
            </label>
            <label>
              {t("fd.watchReason")}
              <input value={why} maxLength={200} onChange={(e) => setWhy(e.target.value)} />
            </label>
            {kind === "account" && <p className="muted">{t("fd.accountHelp")}</p>}
            {addTried && (!valueOk || !expiryOk) && <p className="field-error">{t(valueOk ? "fd.expiryPast" : "fd.valueRequired")}</p>}
            <div className="filter-actions">
              <button type="submit" className="quiet">
                {t("fd.addToList")}
              </button>
            </div>
          </form>
          {changed && !sending && (
            <div className="fd-unsent" role="status">
              <span>{t("fd.unsent")}</span>
              <button type="button" onClick={() => setSending(true)}>
                {t("fd.sendList")}
              </button>
              <button type="button" className="quiet" onClick={() => setDraft(entries ?? [])}>
                {t("fd.discard")}
              </button>
            </div>
          )}
          {sending && (
            <ActionForm
              me={me}
              action="update_watchlists"
              target="watchlists"
              params={{ entries: draft.map(sendable) }}
              title={t("fd.sendList")}
              submit={t("fd.sendList")}
              doneText={t("fd.listSent")}
              cancel={() => setSending(false)}
              done={(msg) => {
                setOutcome(msg);
                setSending(false);
                setReloads((n) => n + 1);
              }}
            />
          )}
        </>
      )}
    </>
  );
}

export function Rules({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const [page, setPage] = useState<FraudPage<Rule>>({ items: [] });
  const [state, setState] = useState<Load>("loading");
  const [proposing, setProposing] = useState<string | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<FraudPage<Rule>>("/api/fraud/rules", { limit: "200" }, ctl.signal)
      .then((p) => {
        setPage(p);
        setState("idle");
      })
      .catch((e: unknown) => !ctl.signal.aborted && setState(stateOf(e)));
    return () => ctl.abort();
  }, []);

  if (state === "denied") return <Denied />;
  const may = (page.allowed_actions ?? []).includes("propose_rule_change");
  const shown = (r: Rule, v?: string) =>
    v === undefined
      ? ""
      : r.unit === "amount" && r.currency
        ? formatAmount(v.includes(".") ? v : `${v}.00`, r.currency, locale)
        : r.unit === "score"
          ? v
          : `${v} ${t(`fdu.${r.unit ?? "count"}` as Key)}`;
  const rule = page.items.find((r) => r.id === proposing);
  return (
    <>
      <p className="muted fd-lede">{t("fd.rulesHelp")}</p>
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
      {rule && (
        <Proposal
          key={rule.id}
          me={me}
          rule={rule}
          shown={shown}
          cancel={() => setProposing(null)}
          done={(msg) => {
            setOutcome(msg);
            setProposing(null);
          }}
        />
      )}
      <div className="results" aria-busy={state === "loading"}>
        <table className="data fd-rules">
          <thead>
            <tr>
              <th scope="col">{t("fd.rule")}</th>
              <th scope="col" className="num">
                {t("fd.current")}
              </th>
              <th scope="col" className="num">
                {t("fd.limit")}
              </th>
              <th scope="col">{t("fd.level")}</th>
              {may && (
                <th scope="col">
                  <span className="visually-hidden">{t("fd.propose")}</span>
                </th>
              )}
            </tr>
          </thead>
          <tbody>
            {page.items.map((r) => (
              <tr key={r.id} className={r.enabled === false ? "fd-closed" : undefined}>
                <td>
                  {r.description}
                  <br />
                  <bdi className="id muted">{r.id}</bdi>
                </td>
                <td className="num">
                  <bdi>{shown(r, r.value)}</bdi>
                </td>
                <td className="num">
                  {r.facepal_limit !== undefined && (
                    <>
                      <bdi>{shown(r, r.facepal_limit)}</bdi>
                      {r.stricter && <span className="muted fd-direction"> {t(r.stricter === "lower" ? "fd.atMost" : "fd.atLeast")}</span>}
                    </>
                  )}
                </td>
                <td>{r.level ? t(`fdl.${r.level}` as Key) : ""}</td>
                {may && (
                  <td>
                    <button type="button" className="quiet" onClick={() => setProposing(r.id)} aria-label={t("fd.proposeFor", { rule: r.description })}>
                      {t("fd.propose")}
                    </button>
                  </td>
                )}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </>
  );
}

function Proposal({ me, rule: r, shown, done, cancel }: { me: Me; rule: Rule; shown: (r: Rule, v?: string) => string; done: (msg: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const [value, setValue] = useState("");
  const problem = proposalProblem(r, value.trim());
  const params = problem
    ? null
    : {
        proposed_value: value.trim(),
        ...(r.unit === "amount" && r.currency ? { currency: r.currency } : {}),
      };
  return (
    <ActionForm
      me={me}
      action="propose_rule_change"
      target={r.id}
      params={params}
      title={t("fd.proposeFor", { rule: r.description })}
      submit={t("fd.sendProposal")}
      doneText={t("fd.proposalApplied")}
      reasonLabel="fd.justification"
      cancel={cancel}
      done={done}
    >
      {(tried) => (
        <>
          <p className="muted">{t(r.level === "model" ? "fd.modelLevelHelp" : "fd.bankLevelHelp")}</p>
          <label>
            {t("fd.newValue", {
              unit: r.unit === "amount" ? (r.currency ?? "") : t(`fdu.${r.unit ?? "count"}` as Key),
            })}
            <input
              inputMode="decimal"
              value={value}
              dir="ltr"
              autoComplete="off"
              onChange={(e) => setValue(e.target.value)}
              aria-invalid={(tried && problem !== null) || undefined}
              aria-describedby="fd-proposal-limit"
            />
          </label>
          <p id="fd-proposal-limit" className="muted">
            {t("fd.nowAndLimit", {
              now: shown(r, r.value),
              limit: r.facepal_limit === undefined ? "–" : shown(r, r.facepal_limit),
            })}
          </p>
          {tried && problem && <p className="field-error">{t(`fdpp.${problem}` as Key)}</p>}
        </>
      )}
    </ActionForm>
  );
}
