// Integrations (BRD "Integration settings and status", IN-01): one status page for the gateway,
// iBURAQ and the bank connector, refreshed every 30 seconds. Settings forms come with IN-04.
import { dateTime, shortTime, timeOfDay } from "../format";
import { duration, useI18n } from "../i18n";
import { ICON, NOT_MONITORED, percent, reasonText, serviceName, sorted, stateName } from "../integrations";
import { useStatus } from "../useStatus";

export function Integrations() {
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
    </div>
  );
}
