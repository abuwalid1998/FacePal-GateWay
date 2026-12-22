// NT-02 (ADR-0046): where the bank's relay sends email, SMS and chat messages, per role or contact
// and severity. Shown in Administration's settings; a change is the whole table, proposed through
// ActionForm for a second administrator. Nothing renders when the BFF does not give the routes.
import { useEffect, useState } from "react";
import { getJson, type Me } from "../api";
import { dateTime } from "../format";
import { useI18n, type Key } from "../i18n";
import { CHANNELS, RECIPIENTS, SEVERITIES, routesParams, validQuiet, validReference, type Channel, type Route, type RoutesPage } from "../notifications";
import { ActionForm } from "./ActionForm";

const CONTACTS = new Set(["HEAD_OF_RISK", "IBURAQ_OPERATIONS", "FINANCE", "CIO", "ENG_ON_CALL", "ENG_LEAD"]);

/** A role is shown by its code, as everywhere in the dashboard; a contact outside it by name. */
export function recipientName(t: (k: Key) => string, r: string): string {
  return CONTACTS.has(r) ? t(`nt.recipient.${r}` as Key) : r;
}

export function NotificationRoutes({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const [data, setData] = useState<RoutesPage | null>(null);
  const [editing, setEditing] = useState(false);
  const [outcome, setOutcome] = useState<string | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<RoutesPage>("/api/admin/notification-routes", undefined, ctl.signal)
      .then(setData)
      .catch(() => undefined);
    return () => ctl.abort();
  }, []);

  if (!data) return null;
  const current = data.current;
  const may = data.allowed_actions.includes("change_notification_routes");
  const channels = (cs: Channel[]) => cs.map((c) => t(`nt.channel.${c}` as Key)).join(", ");

  return (
    <section aria-labelledby="nt-routes-title" className="nt-routes">
      <div className="section-head">
        <h2 id="nt-routes-title">{t("nt.routes")}</h2>
        {may && !editing && (
          <button
            type="button"
            onClick={() => {
              setEditing(true);
              setOutcome(null);
            }}
          >
            {t("nt.change")}
          </button>
        )}
      </div>
      <p className="muted">{t("nt.routesHelp")}</p>
      {outcome && <p role="status">{outcome}</p>}
      {current ? (
        <>
          <p className="muted">{t("nt.routesVersion", { n: current.version, time: dateTime(current.created_at, locale) })}</p>
          <table>
            <caption>{t("nt.routes")}</caption>
            <thead>
              <tr>
                <th scope="col">{t("nt.who")}</th>
                <th scope="col">{t("nt.from")}</th>
                <th scope="col">{t("nt.channels")}</th>
                <th scope="col">{t("nt.reference")}</th>
                <th scope="col">{t("nt.language")}</th>
                <th scope="col">{t("nt.quiet")}</th>
              </tr>
            </thead>
            <tbody>
              {current.routes.map((r, i) => (
                <tr key={i}>
                  <td>{recipientName(t, r.recipient)}</td>
                  <td>{t(`nt.severity.${r.min_severity}` as Key)}</td>
                  <td>{channels(r.channels)}</td>
                  <td>
                    <bdi>{r.reference}</bdi>
                  </td>
                  <td>{t(`nt.lang.${r.language}` as Key)}</td>
                  <td>{r.quiet_from ? <bdi dir="ltr">{`${r.quiet_from}–${r.quiet_to}`}</bdi> : t("nt.quietNone")}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      ) : (
        <p className="empty">{t("nt.routesNone")}</p>
      )}
      {editing && (
        <RoutesForm
          me={me}
          start={current?.routes ?? []}
          done={(m) => {
            setOutcome(m);
            setEditing(false);
          }}
          cancel={() => setEditing(false)}
        />
      )}
    </section>
  );
}

const blank = (): Route => ({ recipient: "OPS", min_severity: "CRITICAL", channels: [], reference: "", language: "en" });

function RoutesForm({ me, start, done, cancel }: { me: Me; start: Route[]; done: (m: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const [routes, setRoutes] = useState<Route[]>(start.length ? start.map((r) => ({ ...r })) : [blank()]);
  const params = routesParams(routes);
  const set = (i: number, change: Partial<Route>) => setRoutes(routes.map((r, j) => (j === i ? { ...r, ...change } : r)));

  return (
    <ActionForm
      me={me}
      action="change_notification_routes"
      target="routes"
      params={params}
      title={t("nt.change")}
      submit={t("nt.propose")}
      doneText={t("nt.done")}
      done={done}
      cancel={cancel}
    >
      {(tried) => (
        <>
          {routes.map((r, i) => {
            const n = i + 1;
            const refBad = tried && !validReference(r.reference);
            const chBad = tried && r.channels.length === 0;
            return (
              <fieldset key={i} className="nt-route">
                <legend>{t("nt.route", { n })}</legend>
                <label>
                  {t("nt.who")}
                  <select value={r.recipient} onChange={(e) => set(i, { recipient: e.target.value })}>
                    {RECIPIENTS.map((x) => (
                      <option key={x} value={x}>
                        {recipientName(t, x)}
                      </option>
                    ))}
                  </select>
                </label>
                <label>
                  {t("nt.from")}
                  <select value={r.min_severity} onChange={(e) => set(i, { min_severity: e.target.value as Route["min_severity"] })}>
                    {SEVERITIES.map((s) => (
                      <option key={s} value={s}>
                        {t(`nt.severity.${s}` as Key)}
                      </option>
                    ))}
                  </select>
                </label>
                <fieldset className="checks" aria-invalid={chBad || undefined} aria-describedby={chBad ? `nt-ch-${n}` : undefined}>
                  <legend>{t("nt.channels")}</legend>
                  {CHANNELS.map((c) => (
                    <label key={c}>
                      <input
                        type="checkbox"
                        checked={r.channels.includes(c)}
                        onChange={() => set(i, { channels: r.channels.includes(c) ? r.channels.filter((x) => x !== c) : [...r.channels, c] })}
                      />
                      {t(`nt.channel.${c}` as Key)}
                    </label>
                  ))}
                </fieldset>
                {chBad && (
                  <p id={`nt-ch-${n}`} className="field-error">
                    {t("nt.channelMissing")}
                  </p>
                )}
                <label>
                  {t("nt.reference")}
                  <input
                    value={r.reference}
                    maxLength={64}
                    dir="ltr"
                    aria-invalid={refBad || undefined}
                    aria-describedby={refBad ? `nt-ref-${n}` : undefined}
                    onChange={(e) => set(i, { reference: e.target.value.trim() })}
                  />
                </label>
                {refBad && (
                  <p id={`nt-ref-${n}`} className="field-error">
                    {t("nt.refInvalid")}
                  </p>
                )}
                <label>
                  {t("nt.language")}
                  <select value={r.language} onChange={(e) => set(i, { language: e.target.value as Route["language"] })}>
                    <option value="en">{t("nt.lang.en")}</option>
                    <option value="ar">{t("nt.lang.ar")}</option>
                  </select>
                </label>
                <label>
                  {t("nt.quietFrom")}
                  <input type="time" value={r.quiet_from ?? ""} aria-describedby={`nt-quiet-${n}`} onChange={(e) => set(i, { quiet_from: e.target.value })} />
                </label>
                <label>
                  {t("nt.quietTo")}
                  <input type="time" value={r.quiet_to ?? ""} aria-describedby={`nt-quiet-${n}`} onChange={(e) => set(i, { quiet_to: e.target.value })} />
                </label>
                <p id={`nt-quiet-${n}`} className={tried && !validQuiet(r) ? "field-error" : "muted"}>
                  {t(tried && !validQuiet(r) ? "nt.quietInvalid" : "nt.quietHelp")}
                </p>
                <button type="button" className="quiet" onClick={() => setRoutes(routes.filter((_, j) => j !== i))}>
                  {t("nt.remove", { n })}
                </button>
              </fieldset>
            );
          })}
          {routes.length < 50 && (
            <button type="button" className="quiet" onClick={() => setRoutes([...routes, blank()])}>
              {t("nt.add")}
            </button>
          )}
          {tried && params === null && routes.every((r) => validReference(r.reference) && r.channels.length > 0 && validQuiet(r)) && <p className="field-error">{t("nt.routesInvalid")}</p>}
        </>
      )}
    </ActionForm>
  );
}
