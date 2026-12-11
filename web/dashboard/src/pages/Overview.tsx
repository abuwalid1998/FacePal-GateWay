// Overview (BRD OV): key figures for the period, the trend with a table view, and a refresh
// every 30 seconds that keeps the period and the view as they were.
import { useCallback, useEffect, useRef, useState } from "react";
import { getJson, type Page, type Stats } from "../api";
import { due, dueText, type ExceptionItem } from "../exceptions";
import { timeOfDay } from "../format";
import { useI18n, type Key } from "../i18n";
import { formatAmount, percent } from "../money";
import { navigate } from "../router";

export const PERIODS = ["15m", "1h", "today", "yesterday", "7d", "30d"] as const;
export const REFRESH_MS = 30_000;

/** `exceptions`: the user's roles open the Exceptions module, so the panel may show. */
export function Overview({ exceptions = false }: { exceptions?: boolean }) {
  const { t, locale } = useI18n();
  const [period, setPeriod] = useState<(typeof PERIODS)[number]>("today");
  const [stats, setStats] = useState<Stats | null>(null);
  const [failed, setFailed] = useState(false);
  const [paused, setPaused] = useState(false);
  const [asTable, setAsTable] = useState(false);
  const [updated, setUpdated] = useState<string | null>(null);
  const [attention, setAttention] = useState<ExceptionItem[] | null>(null);
  const inflight = useRef<AbortController | null>(null);

  const load = useCallback(async () => {
    inflight.current?.abort();
    const ctl = new AbortController();
    inflight.current = ctl;
    try {
      const s = await getJson<Stats>("/api/stats", { period, time_zone: "Asia/Hebron" }, ctl.signal);
      setStats(s);
      setFailed(false);
      if (exceptions) {
        const p = await getJson<Page<ExceptionItem>>("/api/exceptions", { limit: "5" }, ctl.signal).catch(() => null);
        if (p) setAttention(p.items);
      }
      setUpdated(new Date().toISOString());
    } catch (e) {
      if ((e as Error).name !== "AbortError") setFailed(true);
    }
  }, [period, exceptions]);

  useEffect(() => {
    void load();
  }, [load]);

  useEffect(() => {
    if (paused) return;
    const id = window.setInterval(() => void load(), REFRESH_MS);
    return () => window.clearInterval(id);
  }, [load, paused]);

  const totals = stats?.totals ?? {};
  const currency = totals.currency ?? "ILS";
  const figures: { key: Key; value: string }[] = [
    { key: "payments", value: String(totals.count ?? 0) },
    { key: "value", value: formatAmount(totals.value ?? "0.00", currency, locale) },
    { key: "successRate", value: percent(totals.approved ?? 0, totals.count ?? 0) },
    { key: "declined", value: String(totals.declined ?? 0) },
  ];
  const series = stats?.series ?? [];
  const peak = Math.max(1, ...series.map((b) => b.count));

  return (
    <div className="page overview">
      <header className="page-head">
        <h1>{t("module.overview")}</h1>
        <div className="page-tools">
          <label>
            {t("period")}
            <select value={period} onChange={(e) => setPeriod(e.target.value as (typeof PERIODS)[number])}>
              {PERIODS.map((p) => (
                <option key={p} value={p}>
                  {t(`period.${p}` as Key)}
                </option>
              ))}
            </select>
          </label>
          <button type="button" className="quiet" aria-pressed={paused} onClick={() => setPaused((p) => !p)}>
            {paused ? t("resumeRefresh") : t("pauseRefresh")}
          </button>
          <span className="refresh-note" aria-live="polite">
            {paused ? t("refreshPaused") : t("autoRefresh")}
            {updated ? `. ${t("updatedAt", { time: timeOfDay(updated, locale) })}` : ""}
          </span>
        </div>
      </header>

      {failed && (
        <p className="notice" role="status">
          {t("failed")}{" "}
          <button type="button" className="link" onClick={() => void load()}>
            {t("retry")}
          </button>
        </p>
      )}

      <dl className="ledger" aria-busy={stats === null}>
        {figures.map((f) => (
          <div key={f.key} className="ledger-cell">
            <dt>{t(f.key)}</dt>
            <dd>
              <bdi>{stats ? f.value : "…"}</bdi>
            </dd>
          </div>
        ))}
      </dl>

      {exceptions && attention && <Attention items={attention} />}

      <section className="trend" aria-labelledby="trend-title">
        <div className="section-head">
          <h2 id="trend-title">{t("trend")}</h2>
          <button type="button" className="quiet" onClick={() => setAsTable((v) => !v)}>
            {asTable ? t("showChart") : t("showTable")}
          </button>
        </div>
        {asTable ? (
          <table className="data">
            <thead>
              <tr>
                <th scope="col">{t("bucket")}</th>
                <th scope="col" className="num">
                  {t("count")}
                </th>
                <th scope="col" className="num">
                  {t("value")}
                </th>
              </tr>
            </thead>
            <tbody>
              {series.map((b) => (
                <tr key={b.bucket}>
                  <td>{timeOfDay(b.bucket, locale)}</td>
                  <td className="num">{b.count}</td>
                  <td className="num">
                    <bdi>{formatAmount(b.value, currency, locale)}</bdi>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        ) : (
          <ol className="bars" aria-label={t("trend")}>
            {series.map((b) => (
              <li key={b.bucket} title={`${timeOfDay(b.bucket, locale)}: ${b.count}, ${formatAmount(b.value, currency, locale)}`}>
                <span className="bar" style={{ blockSize: `${(b.count / peak) * 100}%` }} />
                <span className="visually-hidden">
                  {timeOfDay(b.bucket, locale)}: {b.count}
                </span>
              </li>
            ))}
          </ol>
        )}
        {!asTable && series.length > 1 && (
          <div className="axis" aria-hidden="true">
            <span>{timeOfDay(series[0]!.bucket, locale)}</span>
            <span>{timeOfDay(series[Math.floor(series.length / 2)]!.bucket, locale)}</span>
            <span>{timeOfDay(series[series.length - 1]!.bucket, locale)}</span>
          </div>
        )}
      </section>
    </div>
  );
}

/** RS-02 on the overview: the five open exceptions nearest their service level, oldest first. */
function Attention({ items }: { items: ExceptionItem[] }) {
  const { t } = useI18n();
  const now = Date.now();
  const breached = items.filter((e) => due(e.due_at, now).breached).length;
  const open = (href: string) => (ev: { preventDefault(): void }) => {
    ev.preventDefault();
    navigate(href);
  };
  return (
    <section className="ov-attention" aria-labelledby="ov-attention-title">
      <div className="section-head">
        <h2 id="ov-attention-title">{t("needsAttention")}</h2>
        <a href="/exceptions" onClick={open("/exceptions")}>
          {t("ex.openQueue")}
        </a>
      </div>
      {items.length === 0 ? (
        <p className="empty">{t("ex.allClear")}</p>
      ) : (
        <>
          <p className="note">{breached > 0 ? t("ex.soonestBreached", { n: breached }) : t("ex.soonest")}</p>
          <ul>
            {items.map((e) => {
              const href = `/exceptions/${encodeURIComponent(e.id)}`;
              return (
                <li key={e.id}>
                  <a href={href} onClick={open(href)}>
                    <span className="ex-code">{e.type}</span> {t(`ex.${e.type}` as Key)}
                  </a>
                  <bdi className="id">{e.payment_id}</bdi>
                  <span className={due(e.due_at, now).breached ? "overdue" : "muted"}>{dueText(t, e.due_at, now)}</span>
                </li>
              );
            })}
          </ul>
        </>
      )}
    </section>
  );
}
