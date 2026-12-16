// Integrations (BRD "Integration settings and status", IN-01, IN-08): one status page for the
// gateway, iBURAQ and the bank connector, refreshed every 30 seconds, and the planned maintenance
// windows (ADR-0045): inside one a service shows the window beside what was measured, and nothing
// is raised for it. Settings forms come with IN-04.
import { useEffect, useState } from "react";
import { getJson, type Me } from "../api";
import { localToIso, windowProblem, type MaintenancePage, type MaintenanceWindow } from "../administration";
import { ActionForm } from "../components/ActionForm";
import { dateTime, shortTime, timeOfDay } from "../format";
import { duration, useI18n, type Key } from "../i18n";
import { ICON, NOT_MONITORED, ORDER, percent, reasonText, serviceName, sorted, stateName } from "../integrations";
import { useStatus } from "../useStatus";

export function Integrations({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const { page, stale, reload } = useStatus(true);
  const items = page ? sorted(page.items) : [];
  const checked = items.map((i) => i.checked_at).filter(Boolean).sort().at(-1);

  return (
    <div className="page integrations">
      <header className="page-head">
        <h1>{t("module.integrations")}</h1>
        <p className="refresh-note" aria-live="polite">
          {t("in.refresh")}
          {checked ? `. ${t("in.checkedAt", { time: timeOfDay(checked, locale) })}` : ""}
        </p>
      </header>
      {stale && (
        <p className="notice" role="status">
          {t("failed")}{" "}
          <button type="button" className="link" onClick={() => void reload()}>
            {t("retry")}
          </button>
        </p>
      )}
      {page && !page.reported && (
        <p className="notice" role="status">
          {t("in.notReported")}
        </p>
      )}
      <ul className="services" aria-busy={page === null}>
        {items.map((s) => (
          <li key={s.service} className={`service istate-${s.state.toLowerCase()}`}>
            <h2>{serviceName(t, s.service)}</h2>
            <p className="service-state">
              <span className="state-icon" aria-hidden="true">
                {ICON[s.state]}
              </span>{" "}
              <strong>{stateName(t, s)}</strong>
              {s.state_reason && <span className="service-reason">{reasonText(t, s)}</span>}
            </p>
            {s.maintenance && (
              <p className="in-window">
                <span className="state-icon" aria-hidden="true">
                  {ICON.MAINTENANCE}
                </span>{" "}
                {t("mw.inWindow", { time: dateTime(s.maintenance.ends_at, locale) })}
              </p>
            )}
            <dl className="fields">
              {s.since && (
                <div>
                  <dt>{t("in.since")}</dt>
                  <dd>
                    <time dateTime={s.since} title={dateTime(s.since, locale)}>
                      {shortTime(s.since, locale)}
                    </time>
                  </dd>
                </div>
              )}
              <div>
                <dt>{t("in.lastSuccess")}</dt>
                <dd>
                  {s.last_success_at ? (
                    <time dateTime={s.last_success_at} title={dateTime(s.last_success_at, locale)}>
                      {shortTime(s.last_success_at, locale)}
                    </time>
                  ) : (
                    t("in.never")
                  )}
                </dd>
              </div>
              <div>
                <dt>{t("in.p95")}</dt>
                <dd>{s.latency_ms_p95 !== undefined ? duration(t, s.latency_ms_p95) : "–"}</dd>
              </div>
              <div>
                <dt>{t(s.service === "iburaq" ? "in.rejectRate" : "in.errorRate")}</dt>
                <dd>
                  <span dir="ltr">{percent(s.error_rate)}</span> <span className="muted">{t("in.of", { n: s.answers })}</span>
                </dd>
              </div>
              {s.unknown_count !== undefined && (
                <div>
                  <dt>{t("in.unknown")}</dt>
                  <dd>{s.unknown_count}</dd>
                </div>
              )}
            </dl>
          </li>
        ))}
      </ul>
      <section className="not-monitored" aria-labelledby="not-monitored-title">
        <h2 id="not-monitored-title">{t("in.notMonitored")}</h2>
        <p className="note">{t("in.notMonitoredHelp")}</p>
        <ul>
          {NOT_MONITORED.map((s) => (
            <li key={s}>{serviceName(t, s)}</li>
          ))}
        </ul>
      </section>
      <Windows me={me} />
    </div>
  );
}

const STATE_ICON: Record<MaintenanceWindow["state"], string> = { SCHEDULED: "◷", ACTIVE: "‖", ENDED: "✓", CANCELLED: "×" };

type WindowMove = { kind: "schedule" } | { kind: "cancel"; w: MaintenanceWindow };

/** IN-08: the declared windows; engineers plan one (a second engineer approves) and end one early (no checker). */
function Windows({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const [data, setData] = useState<MaintenancePage | null>(null);
  const [failed, setFailed] = useState(false);
  const [move, setMove] = useState<WindowMove | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);
  const [reloads, setReloads] = useState(0);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<MaintenancePage>("/api/integrations/maintenance", undefined, ctl.signal)
      .then((d) => {
        setData(d);
        setFailed(false);
      })
      .catch(() => {
        if (!ctl.signal.aborted) setFailed(true);
      });
    return () => ctl.abort();
  }, [reloads]);

  const allowed = data?.allowed_actions ?? [];
  const mayEnd = allowed.includes("cancel_maintenance");
  const finished = (msg: string) => {
    setOutcome(msg);
    setMove(null);
    setReloads((n) => n + 1);
  };

  return (
    <section className="in-windows" aria-labelledby="mw-title">
      <div className="section-head">
        <h2 id="mw-title">{t("mw.title")}</h2>
        {allowed.includes("schedule_maintenance") && (
          <button type="button" onClick={() => setMove({ kind: "schedule" })}>
            {t("mw.plan")}
          </button>
        )}
      </div>
      <p className="note">{t("mw.help")}</p>
      {outcome && (
        <p className="outcome" role="status">
          {outcome}
        </p>
      )}
      {move?.kind === "schedule" && <PlanWindow me={me} done={finished} cancel={() => setMove(null)} />}
      {failed ? (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      ) : !data ? (
        <p aria-busy="true">{t("loading")}</p>
      ) : data.items.length === 0 ? (
        <p className="empty">{t("mw.none")}</p>
      ) : (
        <table className="data mw-list">
          <caption className="visually-hidden">{t("mw.caption")}</caption>
          <thead>
            <tr>
              <th scope="col">{t("mw.service")}</th>
              <th scope="col">{t("mw.starts")}</th>
              <th scope="col">{t("mw.ends")}</th>
              <th scope="col">{t("status")}</th>
              {mayEnd && (
                <th scope="col">
                  <span className="visually-hidden">{t("ad.changes")}</span>
                </th>
              )}
            </tr>
          </thead>
          <tbody>
            {data.items.map((w) => (
              <tr key={w.id} className={`mw-${w.state.toLowerCase()}`}>
                <th scope="row">{serviceName(t, w.service)}</th>
                <td>
                  <time dateTime={w.starts_at}>{dateTime(w.starts_at, locale)}</time>
                </td>
                <td>
                  <time dateTime={w.cancelled_at ?? w.ends_at}>{dateTime(w.cancelled_at ?? w.ends_at, locale)}</time>
                </td>
                <td>
                  <span aria-hidden="true">{STATE_ICON[w.state]}</span> {t(`mw.state.${w.state}` as Key)}
                </td>
                {mayEnd && (
                  <td>
                    {(w.state === "SCHEDULED" || w.state === "ACTIVE") && (
                      <button
                        type="button"
                        className="quiet"
                        aria-label={t(w.state === "ACTIVE" ? "mw.endOf" : "mw.dropOf", { service: serviceName(t, w.service) })}
                        onClick={() => setMove({ kind: "cancel", w })}
                      >
                        {t(w.state === "ACTIVE" ? "mw.endNow" : "mw.drop")}
                      </button>
                    )}
                  </td>
                )}
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {move?.kind === "cancel" && (
        <ActionForm
          key={move.w.id}
          me={me}
          action="cancel_maintenance"
          target={move.w.id}
          params={{}}
          title={t(move.w.state === "ACTIVE" ? "mw.endOf" : "mw.dropOf", { service: serviceName(t, move.w.service) })}
          submit={t("ad.propose")}
          doneText={t(move.w.state === "ACTIVE" ? "mw.ended" : "mw.dropped")}
          done={finished}
          cancel={() => setMove(null)}
        >
          {() => <p className="muted">{t("mw.endHelp")}</p>}
        </ActionForm>
      )}
    </section>
  );
}

function PlanWindow({ me, done, cancel }: { me: Me; done: (m: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const services = [...ORDER, ...NOT_MONITORED];
  const [service, setService] = useState(services[0]!);
  const [starts, setStarts] = useState("");
  const [ends, setEnds] = useState("");
  const s = localToIso(starts);
  const e = localToIso(ends);
  const problem = windowProblem(s, e, Date.now());
  return (
    <ActionForm
      me={me}
      action="schedule_maintenance"
      target={service}
      params={problem ? null : { starts_at: s, ends_at: e }}
      title={t("mw.plan")}
      submit={t("ad.propose")}
      doneText={t("ad.done")}
      done={done}
      cancel={cancel}
    >
      {(tried) => (
        <>
          <label>
            {t("mw.service")}
            <select value={service} onChange={(ev) => setService(ev.target.value)}>
              {services.map((x) => (
                <option key={x} value={x}>
                  {serviceName(t, x)}
                </option>
              ))}
            </select>
          </label>
          <label>
            {t("mw.starts")}
            <input
              type="datetime-local"
              value={starts}
              aria-invalid={(tried && problem === "startsInvalid") || undefined}
              aria-describedby={tried && problem ? "mw-error" : undefined}
              onChange={(ev) => setStarts(ev.target.value)}
            />
          </label>
          <label>
            {t("mw.ends")}
            <input
              type="datetime-local"
              value={ends}
              aria-invalid={(tried && problem === "endsInvalid") || undefined}
              aria-describedby={tried && problem ? "mw-error" : undefined}
              onChange={(ev) => setEnds(ev.target.value)}
            />
          </label>
          {tried && problem && (
            <p id="mw-error" className="field-error">
              {t(`mw.${problem}` as Key)}
            </p>
          )}
          <p className="muted">{t("ad.deviceTime")}</p>
        </>
      )}
    </ActionForm>
  );
}
