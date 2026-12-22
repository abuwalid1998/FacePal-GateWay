// Integrations (BRD "Integration settings and status", IN-01, IN-08): one status page for the
// gateway, iBURAQ and the bank connector, refreshed every 30 seconds, and the planned maintenance
// windows (ADR-0045): inside one a service shows the window beside what was measured, and nothing
// is raised for it. The bank app's rollout (IN-09, ADR-0059) is shown read only to the roles the
// BRD gives Mobile SDK settings; the BFF decides, and a refusal hides the card. The connections'
// own settings (IN-04 to IN-06, ADR-0077) are in components/ConnectionSettings.
import { useEffect, useState } from "react";
import { ApiError, getJson, type Me } from "../api";
import { windowProblem, type MaintenancePage, type MaintenanceWindow } from "../administration";
import { ActionForm } from "../components/ActionForm";
import { ConnectionSettings } from "../components/ConnectionSettings";
import { ZONE, dateTime, localToIso, shortTime, timeOfDay } from "../format";
import { duration, useI18n, type Key } from "../i18n";
import {
  cohortName,
  ICON,
  NOT_MONITORED,
  olderThan,
  ORDER,
  parseCohorts,
  parseShare,
  percent,
  reasonText,
  serviceName,
  shareOf,
  sorted,
  stateName,
  THRESHOLDS,
  type SdkDeviceSummary,
  type SdkRollout,
  type SdkRolloutVersion,
} from "../integrations";
import { useStatus } from "../useStatus";

export function Integrations({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const { page, stale, reload } = useStatus(true);
  const items = page ? sorted(page.items) : [];
  const checked = items
    .map((i) => i.checked_at)
    .filter(Boolean)
    .sort()
    .at(-1);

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
              {s.certificate_expires_at && (
                <div>
                  <dt>{t("in.certificate")}</dt>
                  <dd>
                    <time dateTime={s.certificate_expires_at}>{dateTime(s.certificate_expires_at, locale)}</time>
                  </dd>
                </div>
              )}
            </dl>
          </li>
        ))}
      </ul>
      <Rollout me={me} />
      <ConnectionSettings me={me} />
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

/**
 * IN-09: the rollout the bank's app is signed. IN-04 (ADR-0060): an engineer proposes a change of
 * the share, the groups or the bank's kill switch, from the version on screen; a fraud manager
 * approves it. Thresholds and the oldest SDK version are not changed here.
 */
function Rollout({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const [data, setData] = useState<SdkRollout | null>(null);
  const [state, setState] = useState<"loading" | "shown" | "hidden" | "failed">("loading");
  const [changing, setChanging] = useState(false);
  const [outcome, setOutcome] = useState<string | null>(null);
  const [reloads, setReloads] = useState(0);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<SdkRollout>("/api/integrations/sdk", undefined, ctl.signal)
      .then((d) => {
        setData(d);
        setState("shown");
      })
      .catch((e: unknown) => {
        if (ctl.signal.aborted) return;
        setState(e instanceof ApiError && e.status === 403 ? "hidden" : "failed");
      });
    return () => ctl.abort();
  }, [reloads]);

  if (state === "hidden" || state === "loading") return null;
  const cohorts = data?.cohorts ?? [];
  const mayChange = data?.allowed_actions?.includes("change_sdk_settings") ?? false;
  return (
    <section className="in-rollout" aria-labelledby="rollout-title">
      <div className="section-head">
        <h2 id="rollout-title">{t("sdk.title")}</h2>
        {mayChange && !changing && (
          <button type="button" onClick={() => setChanging(true)}>
            {t("sdk.change")}
          </button>
        )}
      </div>
      <p className="note">{t("sdk.help")}</p>
      {outcome && (
        <p className="outcome" role="status">
          {outcome}
        </p>
      )}
      {state === "failed" || !data ? (
        <p className="notice" role="status">
          {t("sdk.failed")}
        </p>
      ) : (
        <>
          <p className={`rollout-state ${data.kill_switch ? "rollout-off" : "rollout-on"}`}>
            <span className="state-icon" aria-hidden="true">
              {data.kill_switch ? "×" : "✓"}
            </span>{" "}
            <strong>{t(data.kill_switch ? "sdk.off" : "sdk.on")}</strong>
          </p>
          <dl className="fields">
            <div>
              <dt>{t("sdk.share")}</dt>
              <dd>{t("sdk.shareValue", { n: data.rollout_percent })}</dd>
            </div>
            <div>
              <dt>{t("sdk.cohorts")}</dt>
              <dd>{cohorts.length ? cohorts.map((c) => cohortName(t, c)).join(", ") : t("sdk.noCohorts")}</dd>
            </div>
            <div>
              <dt>{t("sdk.minVersion")}</dt>
              <dd>
                <span dir="ltr">{data.min_version}</span>
              </dd>
            </div>
            {data.fallback && (
              <div>
                <dt>{t("sdk.fallback")}</dt>
                <dd>{t(`sdk.fallback.${data.fallback}` as Key)}</dd>
              </div>
            )}
            <div>
              <dt>{t("sdk.lastChange")}</dt>
              <dd>{data.version && data.changed_at ? t("sdk.changedAt", { time: dateTime(data.changed_at, locale), n: data.version }) : t("sdk.fromFile")}</dd>
            </div>
          </dl>
          {changing && (
            <RolloutForm
              me={me}
              now={data}
              done={(msg) => {
                setOutcome(msg);
                setChanging(false);
                setReloads((n) => n + 1);
              }}
              cancel={() => setChanging(false)}
            />
          )}
          {THRESHOLDS.some((k) => data.face_check?.[k]) && (
            <>
              <h3>{t("sdk.thresholds")}</h3>
              <dl className="fields">
                {THRESHOLDS.filter((k) => data.face_check?.[k]).map((k) => (
                  <div key={k}>
                    <dt>{t(`sdk.${k}` as Key)}</dt>
                    <dd>
                      <span dir="ltr">{data.face_check?.[k]}</span>
                    </dd>
                  </div>
                ))}
              </dl>
            </>
          )}
          <DeviceRollout now={data} reloads={reloads} />
          <RolloutHistory
            me={me}
            now={data}
            mayChange={mayChange}
            reloads={reloads}
            done={(msg) => {
              setOutcome(msg);
              setReloads((n) => n + 1);
            }}
          />
        </>
      )}
    </section>
  );
}

/**
 * IN-09 (ADR-0062): how far the rollout has reached the bank's phones. Counts only, from the
 * version each phone's latest approval named; phones on an SDK too old to say are counted apart.
 */
function DeviceRollout({ now, reloads }: { now: SdkRollout; reloads: number }) {
  const { t, locale } = useI18n();
  const [data, setData] = useState<SdkDeviceSummary | null>(null);
  const [state, setState] = useState<"loading" | "shown" | "hidden" | "failed">("loading");

  useEffect(() => {
    const ctl = new AbortController();
    getJson<SdkDeviceSummary>("/api/integrations/sdk/devices", {}, ctl.signal)
      .then((d) => {
        setData(d);
        setState("shown");
      })
      .catch((e: unknown) => {
        if (ctl.signal.aborted) return;
        setState(e instanceof ApiError && e.status === 403 ? "hidden" : "failed");
      });
    return () => ctl.abort();
  }, [reloads]);

  if (state === "hidden" || state === "loading") return null;
  const inForce = now.version ?? 0;
  const label = (v: number) => (v === 0 ? t(v === inForce ? "sdk.startInForce" : "sdk.startValues") : t(v === inForce ? "sdk.changeInForce" : "sdk.changeN", { n: v }));
  return (
    <section className="in-devices" aria-labelledby="devices-title">
      <h3 id="devices-title">{t("dev.title")}</h3>
      {state === "failed" || !data ? (
        <p className="notice" role="status">
          {t("dev.failed")}
        </p>
      ) : data.devices === 0 ? (
        <p className="note">{t("dev.none", { days: data.days })}</p>
      ) : (
        <>
          <p className="devices-reached">
            {t(inForce === 0 ? "dev.reachedStart" : "dev.reached", {
              n: data.by_settings_version.find((r) => r.version === inForce)?.devices ?? 0,
              total: data.devices,
              share: shareOf(data.by_settings_version.find((r) => r.version === inForce)?.devices ?? 0, data.devices),
              v: inForce,
            })}
          </p>
          <p className="note">{t("dev.help", { days: data.days, time: dateTime(data.as_of, locale) })}</p>
          <table className="data devices">
            <caption>{t("dev.byChange")}</caption>
            <thead>
              <tr>
                <th scope="col">{t("sdk.changeCol")}</th>
                <th scope="col">{t("dev.phones")}</th>
                <th scope="col">{t("dev.shareCol")}</th>
              </tr>
            </thead>
            <tbody>
              {data.by_settings_version.map((r) => (
                <tr key={r.version}>
                  <th scope="row">{label(r.version)}</th>
                  <td>{r.devices}</td>
                  <td>{shareOf(r.devices, data.devices)}</td>
                </tr>
              ))}
              {data.not_reported > 0 && (
                <tr>
                  <th scope="row">{t("dev.notReported")}</th>
                  <td>{data.not_reported}</td>
                  <td>{shareOf(data.not_reported, data.devices)}</td>
                </tr>
              )}
            </tbody>
          </table>
          {data.by_sdk_version.length > 0 && (
            <table className="data devices">
              <caption>{t("dev.bySdk")}</caption>
              <thead>
                <tr>
                  <th scope="col">{t("dev.sdkCol")}</th>
                  <th scope="col">{t("dev.phones")}</th>
                  <th scope="col">{t("dev.shareCol")}</th>
                </tr>
              </thead>
              <tbody>
                {data.by_sdk_version.map((r) => (
                  <tr key={r.sdk_version}>
                    <th scope="row">
                      <span dir="ltr">{r.sdk_version}</span>
                      {olderThan(r.sdk_version, now.min_version) && (
                        <span className="below-min">
                          {" "}
                          <span className="state-icon" aria-hidden="true">
                            !
                          </span>{" "}
                          {t("dev.belowMin", { min: now.min_version })}
                        </span>
                      )}
                    </th>
                    <td>{r.devices}</td>
                    <td>{shareOf(r.devices, data.devices)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </>
      )}
    </section>
  );
}

/**
 * IN-05 (ADR-0061): every approved change, newest first, with who made and approved it, ending
 * with FacePal's starting values. "Roll back" proposes that version's values again, from the
 * version in force, through the same approval as any change.
 */
function RolloutHistory({ me, now, mayChange, reloads, done }: { me: Me; now: SdkRollout; mayChange: boolean; reloads: number; done: (m: string) => void }) {
  const { t, locale } = useI18n();
  const [items, setItems] = useState<SdkRolloutVersion[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [state, setState] = useState<"loading" | "shown" | "hidden" | "failed">("loading");
  const [back, setBack] = useState<SdkRolloutVersion | null>(null);

  const load = (cursor: string | undefined, signal?: AbortSignal) =>
    getJson<{ items: SdkRolloutVersion[]; next_cursor?: string | null }>("/api/integrations/sdk/history", { limit: "10", cursor }, signal)
      .then((page) => {
        setItems((before) => (cursor ? [...before, ...page.items] : page.items));
        setNext(page.next_cursor ?? null);
        setState("shown");
      })
      .catch((e: unknown) => {
        if (signal?.aborted) return;
        setState(e instanceof ApiError && e.status === 403 ? "hidden" : "failed");
      });

  useEffect(() => {
    const ctl = new AbortController();
    setBack(null);
    void load(undefined, ctl.signal);
    return () => ctl.abort();
  }, [reloads]);

  if (state === "hidden" || state === "loading") return null;
  const inForce = now.version ?? 0;
  const title = (v: SdkRolloutVersion) => (v.version === 0 ? t("sdk.backToStart") : t("sdk.rollBack", { n: v.version }));
  return (
    <div className="in-history">
      <h3 id="rollout-history-title">{t("sdk.history")}</h3>
      {state === "failed" ? (
        <p className="notice" role="status">
          {t("sdk.historyFailed")}
        </p>
      ) : (
        <>
          <div className="table-scroll" tabIndex={0} role="region" aria-labelledby="rollout-history-title">
            <table className="data">
              <thead>
                <tr>
                  <th scope="col">{t("sdk.changeCol")}</th>
                  <th scope="col">{t("sdk.approvedCol")}</th>
                  <th scope="col">{t("sdk.share")}</th>
                  <th scope="col">{t("sdk.cohorts")}</th>
                  <th scope="col">{t("sdk.stateCol")}</th>
                  <th scope="col">{t("sdk.madeBy")}</th>
                  <th scope="col">{t("sdk.approvedBy")}</th>
                  {mayChange && (
                    <th scope="col">
                      <span className="visually-hidden">{t("sdk.rollBackCol")}</span>
                    </th>
                  )}
                </tr>
              </thead>
              <tbody>
                {items.map((v) => (
                  <tr key={v.version}>
                    <th scope="row">{v.version === 0 ? t("sdk.startValues") : t(v.version === inForce ? "sdk.changeInForce" : "sdk.changeN", { n: v.version })}</th>
                    <td>{v.changed_at ? <time dateTime={v.changed_at}>{dateTime(v.changed_at, locale)}</time> : "—"}</td>
                    <td>{t("sdk.shareValue", { n: v.rollout_percent })}</td>
                    <td>{v.cohorts.length ? v.cohorts.map((c) => cohortName(t, c)).join(", ") : t("sdk.noCohorts")}</td>
                    <td>{t(v.kill_switch ? "sdk.off" : "sdk.on")}</td>
                    <td>{v.changed_by ? <bdi>{v.changed_by}</bdi> : "—"}</td>
                    <td>{v.approved_by ? <bdi>{v.approved_by}</bdi> : "—"}</td>
                    {mayChange && (
                      <td>
                        {v.version !== inForce && (
                          <button type="button" className="quiet" onClick={() => setBack(v)}>
                            {title(v)}
                          </button>
                        )}
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {next && (
            <button type="button" className="quiet" onClick={() => void load(next)}>
              {t("sdk.showEarlier")}
            </button>
          )}
        </>
      )}
      {back && (
        <ActionForm
          key={`rollback-${back.version}`}
          me={me}
          action="change_sdk_settings"
          target="sdk"
          params={{ version: inForce, min_version: now.min_version, rollout_percent: back.rollout_percent, cohorts: back.cohorts, kill_switch: back.kill_switch }}
          title={title(back)}
          submit={t("sdk.propose")}
          doneText={t("sdk.changed")}
          done={done}
          cancel={() => setBack(null)}
        >
          {() => (
            <p className="muted">
              {t("sdk.rollBackHelp", {
                share: back.rollout_percent,
                groups: back.cohorts.length ? back.cohorts.map((c) => cohortName(t, c)).join(", ") : t("sdk.noCohorts"),
                state: t(back.kill_switch ? "sdk.off" : "sdk.on"),
              })}
            </p>
          )}
        </ActionForm>
      )}
    </div>
  );
}

/** IN-04: the new share, groups and kill switch; checked here before anyone is asked to approve. */
function RolloutForm({ me, now, done, cancel }: { me: Me; now: SdkRollout; done: (m: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const [share, setShare] = useState(String(now.rollout_percent));
  const [groups, setGroups] = useState((now.cohorts ?? []).join(", "));
  const [kill, setKill] = useState(now.kill_switch ?? false);
  const percent = parseShare(share);
  const cohorts = parseCohorts(groups);
  const params = percent === null || cohorts === null ? null : { version: now.version ?? 0, min_version: now.min_version, rollout_percent: percent, cohorts, kill_switch: kill };
  return (
    <ActionForm
      me={me}
      action="change_sdk_settings"
      target="sdk"
      params={params}
      title={t("sdk.changeTitle")}
      submit={t("sdk.propose")}
      doneText={t("sdk.changed")}
      done={done}
      cancel={cancel}
    >
      {(tried) => (
        <>
          <p className="muted">{t("sdk.changeHelp", { n: now.version ?? 0 })}</p>
          <label>
            {t("sdk.sharePercent")}
            <input type="number" min={0} max={100} step={1} inputMode="numeric" value={share} onChange={(e) => setShare(e.target.value)} aria-invalid={tried && percent === null} />
          </label>
          {tried && percent === null && <p className="field-error">{t("sdk.shareBad")}</p>}
          <label>
            {t("sdk.groups")}
            <input
              type="text"
              dir="ltr"
              value={groups}
              onChange={(e) => setGroups(e.target.value)}
              aria-invalid={tried && cohorts === null}
              aria-describedby="rollout-groups-help"
            />
          </label>
          <p className="muted" id="rollout-groups-help">
            {t("sdk.groupsHelp")}
          </p>
          {tried && cohorts === null && <p className="field-error">{t("sdk.groupsBad")}</p>}
          <label className="check">
            <input type="checkbox" checked={kill} onChange={(e) => setKill(e.target.checked)} /> {t("sdk.killLabel")}
          </label>
        </>
      )}
    </ActionForm>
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
          <p className="muted">{t("ad.bankTime", { zone: ZONE })}</p>
        </>
      )}
    </ActionForm>
  );
}
