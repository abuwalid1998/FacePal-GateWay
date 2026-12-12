// Customers (CU-01 to CU-06, ADR-0043): one customer's FacePal profile, devices with their last
// face checks, blocks, limits, and the payments and face checks from their devices. Opened by
// FPID or, when customer details are masked, by one of the customer's payments. Every change is
// an action through ActionForm; the buttons are only the `allowed_actions` the BFF sent, and a
// masked value is never offered as a target. No card number and nothing about a face is shown.
import { useEffect, useState, type FormEvent, type ReactNode } from "react";
import { ApiError, getJson, type Me, type Page, type PaymentSummary } from "../api";
import { ActionForm } from "../components/ActionForm";
import {
  BLOCK_REASONS,
  DEVICE_STATUSES,
  METHOD_TYPES,
  activeBlocks,
  awaitsReEnrolment,
  limitProblem,
  masked,
  validRef,
  type Block,
  type BlockReason,
  type Customer,
  type Device,
} from "../customers";
import { type FaceCheck } from "../faceChecks";
import { dateTime, shortTime } from "../format";
import { useI18n, type Key } from "../i18n";
import { formatAmount } from "../money";
import { navigate } from "../router";
import { ResultMark } from "./FaceChecks";

const go = (href: string) => (e: { preventDefault(): void }) => {
  e.preventDefault();
  navigate(href);
};

type View = "profile" | "payments" | "face-checks";

export function Customers({ me, path }: { me: Me; path: string }) {
  const { t } = useI18n();
  const [, , rawRef, sub] = path.split("/");
  const ref = rawRef ? decodeURIComponent(rawRef) : undefined;
  const view: View = sub === "payments" ? "payments" : sub === "face-checks" ? "face-checks" : "profile";
  const base = ref ? `/customers/${encodeURIComponent(ref)}` : "/customers";
  const tab = (to: string, v: View, key: Key) => (
    <a href={to} aria-current={view === v ? "page" : undefined} onClick={go(to)}>
      {t(key)}
    </a>
  );
  return (
    <div className="page customers">
      <header className="page-head">
        <h1>{t("module.customers")}</h1>
        {ref && (
          <nav className="views" aria-label={t("cu.views")}>
            {tab(base, "profile", "cu.profile")}
            {tab(`${base}/payments`, "payments", "cu.payments")}
            {me.modules.includes("face_recognition") && tab(`${base}/face-checks`, "face-checks", "cu.faceChecks")}
          </nav>
        )}
      </header>
      <Finder current={ref} />
      {ref && view === "profile" && <Profile key={ref} me={me} customerRef={ref} />}
      {ref && view === "payments" && <Payments key={ref} me={me} customerRef={ref} />}
      {ref && view === "face-checks" && <Checks key={ref} me={me} customerRef={ref} />}
    </div>
  );
}

function Finder({ current }: { current?: string }) {
  const { t } = useI18n();
  const [value, setValue] = useState(current && !masked(current) ? current : "");
  const [tried, setTried] = useState(false);
  const bad = tried && !validRef(value.trim());
  const submit = (e: FormEvent) => {
    e.preventDefault();
    setTried(true);
    const v = value.trim();
    if (validRef(v)) navigate(`/customers/${encodeURIComponent(v)}`);
  };
  return (
    <form className="filters cu-find" role="search" aria-label={t("cu.find")} onSubmit={submit} noValidate>
      <label>
        {t("cu.ref")}
        <input
          value={value}
          maxLength={45}
          autoComplete="off"
          spellCheck={false}
          aria-invalid={bad || undefined}
          aria-describedby={bad ? "cu-ref-error" : "cu-ref-help"}
          onChange={(e) => setValue(e.target.value)}
        />
      </label>
      <div className="filter-actions">
        <button type="submit">{t("cu.open")}</button>
      </div>
      {bad ? (
        <p id="cu-ref-error" className="field-error">
          {t("cu.refInvalid")}
        </p>
      ) : (
        <p id="cu-ref-help" className="muted cu-help">
          {t("cu.refHelp")}
        </p>
      )}
    </form>
  );
}

type Load = "loading" | "idle" | "denied" | "missing" | "failed";

function failure(e: unknown): Load {
  if (e instanceof ApiError && e.status === 403) return "denied";
  if (e instanceof ApiError && (e.status === 404 || e.status === 400)) return "missing";
  return "failed";
}

function Problem({ state }: { state: Load }) {
  const { t } = useI18n();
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
        {t("cu.notFound")}
      </p>
    );
  if (state === "failed")
    return (
      <p className="notice" role="status">
        {t("failed")}
      </p>
    );
  return null;
}

type Move = { kind: "block"; device?: string } | { kind: "unblock"; block: Block } | { kind: "limits" } | { kind: "reenrol" };

function Profile({ me, customerRef }: { me: Me; customerRef: string }) {
  const { t, locale } = useI18n();
  const [c, setC] = useState<Customer | null>(null);
  const [state, setState] = useState<Load>("loading");
  const [reloads, setReloads] = useState(0);
  const [move, setMove] = useState<Move | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<Customer>(`/api/customers/${encodeURIComponent(customerRef)}`, undefined, ctl.signal)
      .then((x) => {
        setC(x);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(failure(e));
      });
    return () => ctl.abort();
  }, [customerRef, reloads]);

  if (state !== "idle" || !c) return state === "loading" ? <p aria-busy="true">{t("loading")}</p> : <Problem state={state} />;

  const allowed = c.allowed_actions ?? [];
  const may = (a: string) => allowed.includes(a) && !c.masked && !masked(c.fpid);
  const finished = (msg: string) => {
    setOutcome(msg);
    setMove(null);
    setReloads((n) => n + 1);
  };
  const when = (iso?: string) => (iso ? dateTime(iso, locale) : undefined);
  const fields: [Key, string | undefined][] = [
    ["cu.enrolled", when(c.enrolled_at)],
    ["cu.consent", when(c.consent_at)],
    ["cu.idplus", c.idplus_link ? t(`cu.idplus.${c.idplus_link}` as Key) : undefined],
    ["cu.accounts", c.masked_accounts?.length ? c.masked_accounts.join(", ") : undefined],
  ];
  const blocked = activeBlocks(c).some((b) => b.scope === "customer");
  const status = blocked && c.status === "ACTIVE" ? "BLOCKED" : c.status;

  return (
    <div className="cu-profile">
      <section className="cu-head" aria-labelledby="cu-title">
        <h2 id="cu-title">
          {t("cu.fpid")} <bdi className="id">{c.fpid}</bdi>
        </h2>
        <p className={`cu-status cu-${status}`}>
          <span aria-hidden="true">{status === "ACTIVE" ? "✓" : status === "BLOCKED" ? "⛔" : "○"}</span> {t(`cu.status.${status}` as Key)}
        </p>
        {c.masked && <p className="note">{t("masked")}</p>}
        {c.status === "SWITCHED_OFF" && <p className="note">{t("cu.switchedOff")}</p>}
        {c.reenrolment_requested_at && <p className="note cu-reenrol">{t("cu.reenrolSince", { date: dateTime(c.reenrolment_requested_at, locale) })}</p>}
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
        {(may("block_customer") || may("change_customer_limits") || may("force_re_enrolment")) && (
          <div className="filter-actions cu-moves">
            {may("block_customer") && !blocked && (
              <button type="button" aria-expanded={move?.kind === "block" && !move.device} onClick={() => setMove({ kind: "block" })}>
                {t("cu.block")}
              </button>
            )}
            {may("change_customer_limits") && (
              <button type="button" className="quiet" aria-expanded={move?.kind === "limits"} onClick={() => setMove({ kind: "limits" })}>
                {t("cu.changeLimits")}
              </button>
            )}
            {may("force_re_enrolment") && (
              <button type="button" className="quiet" aria-expanded={move?.kind === "reenrol"} onClick={() => setMove({ kind: "reenrol" })}>
                {t("cu.reenrol")}
              </button>
            )}
          </div>
        )}
        {move?.kind === "block" && !move.device && <BlockForm me={me} c={c} cancel={() => setMove(null)} done={finished} />}
        {move?.kind === "limits" && <LimitsForm me={me} c={c} cancel={() => setMove(null)} done={finished} />}
        {move?.kind === "reenrol" && (
          <ActionForm
            me={me}
            action="force_re_enrolment"
            target={c.fpid}
            params={{}}
            title={t("cu.reenrol")}
            submit={t("ex.send")}
            doneText={t("cu.reenrolSent")}
            cancel={() => setMove(null)}
            done={finished}
          >
            {() => <p className="muted">{t("cu.reenrolHelp")}</p>}
          </ActionForm>
        )}
      </section>

      <LimitsTable c={c} />

      <section aria-labelledby="cu-methods">
        <h3 id="cu-methods">{t("cu.methods")}</h3>
        {(c.payment_methods ?? []).length === 0 ? (
          <p className="empty">{t("cu.noMethods")}</p>
        ) : (
          <table className="data cu-methods">
            <thead>
              <tr>
                <th scope="col">{t("cu.label")}</th>
                <th scope="col">{t("cu.methodType")}</th>
                <th scope="col">{t("cu.reference")}</th>
                <th scope="col">{t("cu.default")}</th>
              </tr>
            </thead>
            <tbody>
              {(c.payment_methods ?? []).map((m) => (
                <tr key={m.id}>
                  <td>{m.label ?? <bdi className="id">{m.id}</bdi>}</td>
                  <td>{(METHOD_TYPES as readonly string[]).includes(m.type) ? t(`cu.method.${m.type}` as Key) : m.type}</td>
                  <td>
                    <bdi className="id">{m.masked_reference ?? ""}</bdi>
                  </td>
                  <td>{m.is_default ? "✓" : ""}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>

      <section aria-labelledby="cu-devices">
        <h3 id="cu-devices">{t("cu.devices")}</h3>
        {(c.devices ?? []).length === 0 && <p className="empty">{t("cu.noDevices")}</p>}
        {(c.devices ?? []).map((d) => (
          <DeviceCard
            key={d.id}
            c={c}
            d={d}
            faceModule={me.modules.includes("face_recognition")}
            blockable={may("block_customer") && !blocked && !masked(d.id) && !d.revoked_at && !activeBlocks(c).some((b) => b.device_id === d.id)}
            onBlock={() => setMove({ kind: "block", device: d.id })}
          >
            {move?.kind === "block" && move.device === d.id && <BlockForm me={me} c={c} device={d.id} cancel={() => setMove(null)} done={finished} />}
          </DeviceCard>
        ))}
      </section>

      <section aria-labelledby="cu-blocks">
        <h3 id="cu-blocks">{t("cu.blocks")}</h3>
        {(c.blocks ?? []).length === 0 ? (
          <p className="empty">{t("cu.noBlocks")}</p>
        ) : (
          <table className="data cu-blocks">
            <thead>
              <tr>
                <th scope="col">{t("cu.scope")}</th>
                <th scope="col">{t("cu.reasonCode")}</th>
                {!c.masked && <th scope="col">{t("cu.note")}</th>}
                <th scope="col">{t("cu.blockedAt")}</th>
                <th scope="col">{t("cu.by")}</th>
                <th scope="col">{t("cu.state")}</th>
              </tr>
            </thead>
            <tbody>
              {(c.blocks ?? []).map((b) => (
                <tr key={b.id} className={b.active ? "cu-active" : undefined}>
                  <td>{b.scope === "device" && b.device_id ? <bdi className="id">{b.device_id}</bdi> : t("cu.wholeCustomer")}</td>
                  <td>{b.reason_code && (BLOCK_REASONS as readonly string[]).includes(b.reason_code) ? t(`cu.reason.${b.reason_code}` as Key) : (b.reason_code ?? "")}</td>
                  {!c.masked && <td>{b.reason ?? ""}</td>}
                  <td>{b.created_at ? shortTime(b.created_at, locale) : ""}</td>
                  <td>
                    <bdi className="id">{b.created_by ?? ""}</bdi>
                  </td>
                  <td>
                    {b.active ? (
                      <>
                        <span className="cu-inforce">
                          <span aria-hidden="true">⛔</span> {t("cu.inForce")}
                        </span>{" "}
                        {may("unblock_customer") && (
                          <button type="button" className="quiet" onClick={() => setMove({ kind: "unblock", block: b })}>
                            {t("cu.unblock")}
                          </button>
                        )}
                      </>
                    ) : b.lifted_at ? (
                      t("cu.lifted", { date: shortTime(b.lifted_at, locale) })
                    ) : (
                      ""
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
        {move?.kind === "unblock" && (
          <ActionForm
            me={me}
            action="unblock_customer"
            target={c.fpid}
            params={{ block_id: move.block.id }}
            title={t("cu.unblock")}
            submit={t("ex.send")}
            doneText={t("cu.unblocked")}
            cancel={() => setMove(null)}
            done={finished}
          />
        )}
      </section>
    </div>
  );
}

function LimitsTable({ c }: { c: Customer }) {
  const { t, locale } = useI18n();
  const caps = c.limit_caps;
  const currency = c.limits?.currency ?? caps?.currency;
  const money = (v?: string) => (v && currency ? <bdi>{formatAmount(v, currency, locale)}</bdi> : "");
  if (!c.limits && !caps) return null;
  return (
    <section aria-labelledby="cu-limits">
      <h3 id="cu-limits">{t("cu.limits")}</h3>
      <table className="data cu-limits">
        <caption className="visually-hidden">{t("cu.limitsCaption")}</caption>
        <thead>
          <tr>
            <td />
            <th scope="col" className="num">
              {t("cu.current")}
            </th>
            <th scope="col" className="num">
              {t("cu.ceiling")}
            </th>
            <th scope="col" className="num">
              {t("cu.iburaqCap")}
            </th>
          </tr>
        </thead>
        <tbody>
          <tr>
            <th scope="row">{t("cu.perPayment")}</th>
            <td className="num">{c.limits ? money(c.limits.per_payment) : t("cu.bankLimits")}</td>
            <td className="num">{money(caps?.per_payment)}</td>
            <td className="num">{money(caps?.iburaq_per_payment)}</td>
          </tr>
          <tr>
            <th scope="row">{t("cu.perDay")}</th>
            <td className="num">{c.limits ? money(c.limits.per_day) : t("cu.bankLimits")}</td>
            <td className="num">{money(caps?.per_day)}</td>
            <td className="num">{money(caps?.iburaq_per_day)}</td>
          </tr>
        </tbody>
      </table>
    </section>
  );
}

function DeviceCard({
  c,
  d,
  faceModule,
  blockable,
  onBlock,
  children,
}: {
  c: Customer;
  d: Device;
  faceModule: boolean;
  blockable: boolean;
  onBlock: () => void;
  children?: ReactNode;
}) {
  const { t, locale } = useI18n();
  const status = d.revoked_at ? "REVOKED" : awaitsReEnrolment(c, d) && d.status === "ACTIVE" ? "REENROLMENT_REQUIRED" : (d.status ?? "ACTIVE");
  const id = `cu-dev-${d.id.replace(/[^A-Za-z0-9_-]/g, "_")}`;
  const fields: [Key, string | undefined][] = [
    ["cu.os", [d.platform, d.os].filter(Boolean).join(" ") || undefined],
    ["cu.sdk", d.sdk_version],
    ["cu.enrolled", d.enrolled_at ? dateTime(d.enrolled_at, locale) : undefined],
    ["cu.lastUsed", d.face_checks ? (d.last_used_at ? dateTime(d.last_used_at, locale) : t("cu.never")) : undefined],
    ["cu.removed", d.revoked_at ? dateTime(d.revoked_at, locale) : undefined],
  ];
  return (
    <article className={`cu-device${d.revoked_at ? " cu-revoked" : ""}`} aria-labelledby={id}>
      <div className="section-head">
        <h4 id={id}>
          {d.model ?? t("cu.device")} <bdi className="id muted">{d.id}</bdi>
        </h4>
        <span className={`cu-dstatus cu-d-${status}`}>
          <span aria-hidden="true">{status === "ACTIVE" ? "✓" : status === "REVOKED" ? "○" : "⛔"}</span>{" "}
          {(DEVICE_STATUSES as readonly string[]).includes(status) ? t(`cu.deviceStatus.${status}` as Key) : status}
        </span>
      </div>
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
      {blockable && (
        <button type="button" className="quiet" onClick={onBlock}>
          {t("cu.blockDevice")}
        </button>
      )}
      {children}
      <h5>{t("cu.attestations")}</h5>
      {(d.attestations ?? []).length === 0 ? (
        <p className="muted">{t("cu.noAttestations")}</p>
      ) : (
        <ul className="cu-attest">
          {(d.attestations ?? []).map((a, i) => (
            <li key={`${a.at}-${i}`}>
              {a.at && <time dateTime={a.at}>{shortTime(a.at, locale)}</time>} {a.type} <span className="muted">SHA-256</span> <bdi className="id fd-hash">{a.sha256}</bdi>
            </li>
          ))}
        </ul>
      )}
      {d.face_checks && (
        <>
          <h5>{t("cu.lastChecks")}</h5>
          {d.face_checks.length === 0 ? <p className="muted">{t("cu.noChecks")}</p> : <CheckTable rows={d.face_checks} faceModule={faceModule} withDevice={false} />}
        </>
      )}
    </article>
  );
}

function CheckTable({ rows, faceModule, withDevice }: { rows: FaceCheck[]; faceModule: boolean; withDevice: boolean }) {
  const { t, locale } = useI18n();
  return (
    <table className="data cu-checks">
      <thead>
        <tr>
          <th scope="col">{t("cu.time")}</th>
          <th scope="col">{t("fc.result")}</th>
          <th scope="col" className="num">
            {t("cu.matchScore")}
          </th>
          {withDevice && <th scope="col">{t("cu.device")}</th>}
        </tr>
      </thead>
      <tbody>
        {rows.map((f) => {
          const when = f.created_at ? shortTime(f.created_at, locale) : f.id;
          const href = `/face-checks/${encodeURIComponent(f.id)}`;
          return (
            <tr key={f.id}>
              <td>
                {faceModule ? (
                  <a href={href} onClick={go(href)}>
                    {when}
                  </a>
                ) : (
                  when
                )}
              </td>
              <td>
                <ResultMark result={f.result} />
              </td>
              <td className="num">{f.scores?.match === undefined ? "" : f.scores.match.toFixed(2)}</td>
              {withDevice && (
                <td>
                  {f.device?.model ?? ""} <bdi className="id muted">{f.device_id ?? ""}</bdi>
                </td>
              )}
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

function BlockForm({ me, c, device, done, cancel }: { me: Me; c: Customer; device?: string; done: (m: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const devices = (c.devices ?? []).filter((d) => !d.revoked_at && !masked(d.id));
  const [scope, setScope] = useState<"customer" | "device">(device ? "device" : "customer");
  const [deviceId, setDeviceId] = useState(device ?? "");
  const [reason, setReason] = useState<BlockReason | "">("");
  const ready = reason !== "" && (scope === "customer" || deviceId !== "");
  const params = ready ? { scope, reason_code: reason, ...(scope === "device" ? { device_id: deviceId } : {}) } : null;
  return (
    <ActionForm
      me={me}
      action="block_customer"
      target={c.fpid}
      params={params}
      title={scope === "device" ? t("cu.blockDevice") : t("cu.block")}
      submit={t("ex.send")}
      doneText={t("cu.blocked")}
      cancel={cancel}
      done={done}
    >
      {(tried) => (
        <>
          <label>
            {t("cu.scope")}
            <select value={scope} onChange={(e) => setScope(e.target.value as "customer" | "device")}>
              <option value="customer">{t("cu.wholeCustomer")}</option>
              {devices.length > 0 && <option value="device">{t("cu.device")}</option>}
            </select>
          </label>
          {scope === "device" && (
            <label>
              {t("cu.device")}
              <select value={deviceId} aria-invalid={(tried && !deviceId) || undefined} onChange={(e) => setDeviceId(e.target.value)}>
                <option value="">{t("ex.choose")}</option>
                {devices.map((d) => (
                  <option key={d.id} value={d.id}>
                    {d.model ? `${d.model} (${d.id})` : d.id}
                  </option>
                ))}
              </select>
            </label>
          )}
          <label>
            {t("cu.reasonCode")}
            <select value={reason} aria-invalid={(tried && !reason) || undefined} onChange={(e) => setReason(e.target.value as BlockReason)}>
              <option value="">{t("ex.choose")}</option>
              {BLOCK_REASONS.map((r) => (
                <option key={r} value={r}>
                  {t(`cu.reason.${r}` as Key)}
                </option>
              ))}
            </select>
          </label>
        </>
      )}
    </ActionForm>
  );
}

function LimitsForm({ me, c, done, cancel }: { me: Me; c: Customer; done: (m: string) => void; cancel: () => void }) {
  const { t, locale } = useI18n();
  const caps = c.limit_caps;
  const currency = c.limits?.currency ?? caps?.currency ?? "";
  const [perPayment, setPerPayment] = useState(c.limits?.per_payment ?? "");
  const [perDay, setPerDay] = useState(c.limits?.per_day ?? "");
  const problem = limitProblem(perPayment.trim(), perDay.trim(), caps);
  const cap =
    problem === "cap_payment"
      ? caps?.iburaq_per_payment
      : problem === "cap_day"
        ? caps?.iburaq_per_day
        : problem === "bank_payment"
          ? caps?.per_payment
          : problem === "bank_day"
            ? caps?.per_day
            : undefined;
  const params = problem === null && currency ? { per_payment: perPayment.trim(), per_day: perDay.trim(), currency } : null;
  return (
    <ActionForm
      me={me}
      action="change_customer_limits"
      target={c.fpid}
      params={params}
      title={t("cu.changeLimits")}
      submit={t("ex.send")}
      doneText={t("cu.limitsChanged")}
      cancel={cancel}
      done={done}
    >
      {(tried) => (
        <>
          <label>
            {t("cu.perPayment")} <bdi>{currency}</bdi>
            <input inputMode="decimal" value={perPayment} aria-invalid={(tried && problem !== null) || undefined} onChange={(e) => setPerPayment(e.target.value)} />
          </label>
          <label>
            {t("cu.perDay")} <bdi>{currency}</bdi>
            <input inputMode="decimal" value={perDay} aria-invalid={(tried && problem !== null) || undefined} onChange={(e) => setPerDay(e.target.value)} />
          </label>
          {problem && (tried || problem.startsWith("cap") || problem.startsWith("bank")) && (
            <p className="field-error" role="alert">
              {t(`cu.problem.${problem}` as Key, { cap: cap ? formatAmount(cap, currency, locale) : "" })}
            </p>
          )}
        </>
      )}
    </ActionForm>
  );
}

function useHistory<T>(path: string) {
  const [rows, setRows] = useState<T[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [state, setState] = useState<Load>("loading");
  useEffect(() => {
    const ctl = new AbortController();
    getJson<Page<T>>(path, { limit: "50" }, ctl.signal)
      .then((p) => {
        setRows(p.items);
        setCursor(p.next_cursor ?? null);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(failure(e));
      });
    return () => ctl.abort();
  }, [path]);
  const more = async () => {
    if (!cursor) return;
    const p = await getJson<Page<T>>(path, { limit: "50", cursor });
    setRows((r) => [...r, ...p.items]);
    setCursor(p.next_cursor ?? null);
  };
  return { rows, cursor, state, more };
}

function Payments({ me, customerRef }: { me: Me; customerRef: string }) {
  const { t, locale } = useI18n();
  const { rows, cursor, state, more } = useHistory<PaymentSummary>(`/api/customers/${encodeURIComponent(customerRef)}/payments`);
  if (state !== "idle") return state === "loading" ? <p aria-busy="true">{t("loading")}</p> : <Problem state={state} />;
  const tx = me.modules.includes("transactions");
  return (
    <section aria-labelledby="cu-pay">
      <h2 id="cu-pay">{t("cu.payments")}</h2>
      <p className="muted">{t("cu.historyNote")}</p>
      {rows.length === 0 ? (
        <p className="empty">{t("cu.noPayments")}</p>
      ) : (
        <table className="data cu-payments">
          <thead>
            <tr>
              <th scope="col">{t("created")}</th>
              <th scope="col">{t("paymentId")}</th>
              <th scope="col" className="num">
                {t("amount")}
              </th>
              <th scope="col">{t("status")}</th>
              <th scope="col">{t("merchant")}</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((p) => {
              const href = `/transactions/${encodeURIComponent(p.id)}`;
              return (
                <tr key={p.id}>
                  <td>{shortTime(p.created_at, locale)}</td>
                  <td>
                    {tx ? (
                      <a href={href} onClick={go(href)}>
                        <bdi className="id">{p.id}</bdi>
                      </a>
                    ) : (
                      <bdi className="id">{p.id}</bdi>
                    )}
                  </td>
                  <td className="num">
                    <bdi>{formatAmount(p.amount, p.currency, locale)}</bdi>
                  </td>
                  <td>{p.status}</td>
                  <td>
                    <bdi>{p.merchant_id ?? ""}</bdi>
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
    </section>
  );
}

function Checks({ me, customerRef }: { me: Me; customerRef: string }) {
  const { t } = useI18n();
  const { rows, cursor, state, more } = useHistory<FaceCheck>(`/api/customers/${encodeURIComponent(customerRef)}/face-checks`);
  if (state !== "idle") return state === "loading" ? <p aria-busy="true">{t("loading")}</p> : <Problem state={state} />;
  return (
    <section aria-labelledby="cu-fc">
      <h2 id="cu-fc">{t("cu.faceChecks")}</h2>
      <p className="privacy">
        <span aria-hidden="true">🔒</span> {t("fc.privacy")}
      </p>
      {rows.length === 0 ? <p className="empty">{t("cu.noFaceChecks")}</p> : <CheckTable rows={rows} faceModule={me.modules.includes("face_recognition")} withDevice />}
      {cursor && (
        <button type="button" className="quiet" onClick={() => void more()}>
          {t("more")}
        </button>
      )}
    </section>
  );
}
