// Reports (BRD "Report catalogue", RP-F1, RP-F3 to RP-F5, ADR-0030): the reports the user's
// roles may run, a run form, the user's own runs, and one run on screen with its watermark on
// every printed page. The CSV, Excel and PDF are the BFF's stored files (ADR-0072).
import { useEffect, useState, type FormEvent } from "react";
import { ApiError, getJson, newKey, postJson, type Me } from "../api";
import { ExportApproval } from "../components/ExportList";
import { ZONE, dateTime, shortTime } from "../format";
import { useI18n, type Key } from "../i18n";
import {
  BY_MERCHANT,
  FORMATS,
  GROUPS,
  LAKEHOUSE,
  MERCHANT,
  MONTHLY,
  SNAPSHOT,
  cellText,
  defaultPeriod,
  fileUrl,
  zones,
  isNumeric,
  validPeriod,
  type CatalogueItem,
  type CustomReport,
  type Run,
  type RunSummary,
} from "../reports";
import { navigate, useLocation } from "../router";
import { ReportBuilder } from "./ReportBuilder";
import { ScheduleForm, ScheduleList, type Schedule } from "./ReportSchedules";

const nameKey = (id: string) => `rpn.${id}` as Key;

/** Each date in its own isolate, so an Arabic line never reorders a date's digits. */
function Period({ from, to }: { from: string; to: string }) {
  const { t } = useI18n();
  return (
    <>
      <bdi dir="ltr">{from}</bdi> {t("rp.until")} <bdi dir="ltr">{to}</bdi>
    </>
  );
}

/** Code values shown in words on screen; the CSV keeps the codes. */
const CODED = new Set(["funding_source", "station", "age_band", "dormant", "unmasked", "service"]);
const VALUES = new Set(["account", "card", "gateway", "bank", "iburaq", "connector", "end_to_end", "under_1h", "1h_to_4h", "4h_to_24h", "1d_to_3d", "over_3d", "yes", "no"]);

export function Reports({ me, path }: { me: Me; path: string }) {
  const runId = path.startsWith("/reports/runs/") ? decodeURIComponent(path.split("/")[3] ?? "") : undefined;
  return runId ? <RunView id={runId} me={me} /> : <Catalogue me={me} />;
}

function Catalogue({ me }: { me: Me }) {
  const { t, locale, lang } = useI18n();
  const { search } = useLocation();
  const [items, setItems] = useState<CatalogueItem[] | null>(null);
  const [runs, setRuns] = useState<RunSummary[] | null>(null);
  const [saved, setSaved] = useState<CustomReport[]>([]);
  const [schedules, setSchedules] = useState<Schedule[]>([]);
  const [failed, setFailed] = useState(false);
  const chosen = items?.find((i) => i.id === search.get("report") && i.available);
  const custom = saved.find((c) => c.id === search.get("custom") && c.report_id === chosen?.id);

  useEffect(() => {
    getJson<{ items: CatalogueItem[] }>("/api/reports")
      .then((r) => setItems(r.items))
      .catch(() => setFailed(true));
    getJson<{ items: RunSummary[] }>("/api/reports/runs")
      .then((r) => setRuns(r.items))
      .catch(() => setFailed(true));
    getJson<{ items: CustomReport[] }>("/api/reports/custom")
      .then((r) => setSaved(r.items))
      .catch(() => setFailed(true));
    getJson<{ items: Schedule[] }>("/api/reports/schedules")
      .then((r) => setSchedules(r.items))
      .catch(() => setFailed(true));
  }, []);

  return (
    <div className="page reports">
      <header className="page-head">
        <h1>{t("module.reports")}</h1>
      </header>
      {failed && (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      )}
      <div className="reports-layout">
        <section className="report-list" aria-labelledby="catalogue-title" aria-busy={items === null}>
          <h2 id="catalogue-title">{t("rp.catalogue")}</h2>
          {items?.length === 0 && <p>{t("rp.none")}</p>}
          {GROUPS.filter((g) => items?.some((i) => i.group === g)).map((g) => (
            <div key={g} className="report-group">
              <h3 id={`rpg-${g}`}>{t(`rpg.${g}` as Key)}</h3>
              <ul aria-labelledby={`rpg-${g}`}>
                {items!
                  .filter((i) => i.group === g)
                  .map((i) => (
                    <li key={i.id} className={i.available ? undefined : "later"}>
                      {i.available ? (
                        <a
                          href={`/reports?report=${i.id}`}
                          aria-current={chosen?.id === i.id ? "true" : undefined}
                          onClick={(e) => {
                            e.preventDefault();
                            navigate(`/reports?report=${i.id}`);
                          }}
                        >
                          <span className="report-id">{i.id}</span> {t(nameKey(i.id))}
                        </a>
                      ) : (
                        <span>
                          <span className="report-id">{i.id}</span> {t(nameKey(i.id))} <span className="tag">{t("rp.later")}</span>
                        </span>
                      )}
                      {i.regulatory && <span className="tag">{t("rp.regulatory")}</span>}
                    </li>
                  ))}
              </ul>
            </div>
          ))}
          {saved.length > 0 && (
            <div className="report-group">
              <h3 id="rpg-own">{t("rb.own")}</h3>
              <ul aria-labelledby="rpg-own">
                {saved.map((c) => (
                  <li key={c.id}>
                    <a
                      href={`/reports?report=${c.report_id}&custom=${c.id}`}
                      aria-current={custom?.id === c.id ? "true" : undefined}
                      onClick={(e) => {
                        e.preventDefault();
                        navigate(`/reports?report=${c.report_id}&custom=${c.id}`);
                      }}
                    >
                      <span className="report-id">{c.report_id}</span> <bdi>{c.name}</bdi>
                    </a>
                  </li>
                ))}
              </ul>
            </div>
          )}
        </section>
        <section className="report-run" aria-labelledby="run-title">
          {!chosen ? (
            <p id="run-title">{t("rp.choose")}</p>
          ) : search.get("build") ? (
            <ReportBuilder key={`build-${chosen.id}`} report={chosen} me={me} onSaved={(r) => setSaved((all) => [r, ...all])} />
          ) : search.get("schedule") ? (
            <ScheduleForm key={`schedule-${custom?.id ?? chosen.id}`} report={chosen} custom={custom} me={me} onSaved={(r) => setSchedules((all) => [r, ...all])} />
          ) : (
            <RunForm
              key={custom?.id ?? chosen.id}
              report={chosen}
              custom={custom}
              me={me}
              onDeleted={(id) => {
                setSaved((all) => all.filter((c) => c.id !== id));
                navigate(`/reports?report=${chosen.id}`);
              }}
            />
          )}
        </section>
      </div>
      {schedules.length > 0 && <ScheduleList items={schedules} me={me} onDeleted={(id) => setSchedules((all) => all.filter((r) => r.id !== id))} />}
      <section aria-labelledby="history-title" className="report-history">
        <h2 id="history-title">{t("rp.history")}</h2>
        {runs?.length === 0 && <p>{t("rp.historyEmpty")}</p>}
        {runs && runs.length > 0 && (
          <table className="data">
            <thead>
              <tr>
                <th scope="col">{t("rp.col.report")}</th>
                <th scope="col">{t("rp.col.period")}</th>
                <th scope="col" className="num">
                  {t("rp.col.rows")}
                </th>
                <th scope="col">{t("rp.col.runAt")}</th>
                <th scope="col">
                  {t("rp.col.files")}
                </th>
              </tr>
            </thead>
            <tbody>
              {runs.map((r) => (
                <tr key={r.id}>
                  <td>
                    <a
                      href={`/reports/runs/${r.id}`}
                      onClick={(e) => {
                        e.preventDefault();
                        navigate(`/reports/runs/${r.id}`);
                      }}
                    >
                      <bdi>{r.report_id}</bdi> {r.custom_name ? <bdi>{r.custom_name}</bdi> : t(nameKey(r.report_id))}
                    </a>
                  </td>
                  <td>
                    <Period from={r.from} to={r.to} />
                  </td>
                  <td className="num">{r.row_count}</td>
                  <td>
                    <time dateTime={r.requested_at} title={dateTime(r.requested_at, locale)}>
                      {shortTime(r.requested_at, locale)}
                    </time>
                  </td>
                  <td>
                    <span className="report-files">
                      {r.export === "needs_approval" && t("rp.needsApproval")}
                      {(r.export ?? "allowed") === "allowed" &&
                        FORMATS.map((f) => (
                          <a key={f} href={fileUrl(r.id, f, lang)} download aria-label={`${t(`rp.download.${f}`)} ${r.report_id} ${r.from}`}>
                            {t(`rp.format.${f}`)}
                          </a>
                        ))}
                    </span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>
    </div>
  );
}

/** UTC, the bank's own zone, or another zone an earlier run was made in. */
const zoneName = (t: ReturnType<typeof useI18n>["t"], z: string) => (z === "UTC" ? t("rp.zone.UTC") : z === ZONE ? t("rp.zone.bank", { zone: z }) : z);

function RunForm({ report, custom, me, onDeleted }: { report: CatalogueItem; custom?: CustomReport; me: Me; onDeleted: (id: string) => void }) {
  const { t } = useI18n();
  const [form, setForm] = useState({
    ...defaultPeriod(),
    time_zone: zones()[0]!,
    merchant_id: "",
  });
  const [key] = useState(newKey);
  const [tried, setTried] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const periodBad = tried && !validPeriod(form.from, form.to);
  const merchantBad = tried && form.merchant_id !== "" && !MERCHANT.test(form.merchant_id);

  const submit = async (ev: FormEvent) => {
    ev.preventDefault();
    setTried(true);
    if (!validPeriod(form.from, form.to) || (form.merchant_id !== "" && !MERCHANT.test(form.merchant_id))) return;
    setBusy(true);
    setError(null);
    try {
      const body = {
        report_id: report.id,
        from: form.from,
        to: form.to,
        time_zone: form.time_zone,
        ...(custom ? { custom_id: custom.id } : {}),
        ...(BY_MERCHANT.has(report.id) && form.merchant_id ? { merchant_id: form.merchant_id } : {}),
      };
      const run = await postJson<Run>("/api/reports/runs", me.csrf_token, body, key);
      navigate(`/reports/runs/${run.id}`);
    } catch (err) {
      const code = err instanceof ApiError ? err.code : "NETWORK";
      const known = code === "TOO_MANY_ROWS" || code === "GATEWAY_UNAVAILABLE" || code === "REPORT_NOT_READY";
      setError(known ? t(`rp.refused.${code}` as Key) : t("rp.refused", { code }));
      setBusy(false);
    }
  };

  const remove = async (id: string) => {
    setBusy(true);
    try {
      await postJson<void>(`/api/reports/custom/${encodeURIComponent(id)}/delete`, me.csrf_token, {}, newKey());
      onDeleted(id);
    } catch (err) {
      setError(
        t("rb.refused", {
          code: err instanceof ApiError ? err.code : "NETWORK",
        }),
      );
      setBusy(false);
    }
  };

  return (
    <form className="run-form" onSubmit={(ev) => void submit(ev)} noValidate aria-labelledby="run-title">
      <h2 id="run-title">
        <span className="report-id">{report.id}</span> {custom ? <bdi>{custom.name}</bdi> : t(nameKey(report.id))}
      </h2>
      {custom && <p className="hint">{t("rb.basedOn", { name: t(nameKey(report.id)) })}</p>}
      {SNAPSHOT.has(report.id) && <p className="hint">{t("rp.snapshot")}</p>}
      {LAKEHOUSE.has(report.id) && <p className="hint">{t(MONTHLY.has(report.id) ? "rp.monthly" : "rp.businessDays")}</p>}
      <fieldset aria-describedby={periodBad ? "period-error" : undefined}>
        <legend>{t("rp.col.period")}</legend>
        <label>
          {t("rp.from")}
          <input type="date" required value={form.from} aria-invalid={periodBad || undefined} onChange={(e) => setForm((f) => ({ ...f, from: e.target.value }))} />
        </label>
        <label>
          {t("rp.to")}
          <input type="date" required value={form.to} aria-invalid={periodBad || undefined} onChange={(e) => setForm((f) => ({ ...f, to: e.target.value }))} />
        </label>
      </fieldset>
      {periodBad && (
        <p id="period-error" className="field-error">
          {t("rp.badPeriod")}
        </p>
      )}
      {!LAKEHOUSE.has(report.id) && (
        <label>
          {t("rp.zone")}
          <select value={form.time_zone} onChange={(e) => setForm((f) => ({ ...f, time_zone: e.target.value }))}>
            {zones().map((z) => (
              <option key={z} value={z}>
                {zoneName(t, z)}
              </option>
            ))}
          </select>
        </label>
      )}
      {BY_MERCHANT.has(report.id) && (
        <>
          <label>
            {t("rp.merchant")}
            <input
              value={form.merchant_id}
              dir="ltr"
              spellCheck={false}
              aria-invalid={merchantBad || undefined}
              aria-describedby={merchantBad ? "merchant-error" : "merchant-help"}
              onChange={(e) => setForm((f) => ({ ...f, merchant_id: e.target.value.trim() }))}
            />
          </label>
          <p id="merchant-help" className="hint">
            {t("rp.merchantHelp")}
          </p>
          {merchantBad && (
            <p id="merchant-error" className="field-error">
              {t("rp.badMerchant")}
            </p>
          )}
        </>
      )}
      {error && (
        <p className="field-error" role="alert">
          {error}
        </p>
      )}
      <button type="submit" disabled={busy}>
        {busy ? t("rp.running") : t("rp.run")}
      </button>
      <a
        href={`/reports?report=${report.id}${custom ? `&custom=${custom.id}` : ""}&schedule=1`}
        onClick={(e) => {
          e.preventDefault();
          navigate(`/reports?report=${report.id}${custom ? `&custom=${custom.id}` : ""}&schedule=1`);
        }}
      >
        {t("rs.start")}
      </a>
      {custom ? (
        <button type="button" className="quiet" disabled={busy} onClick={() => void remove(custom.id)}>
          {t("rb.delete")}
        </button>
      ) : (
        report.columns && (
          <a
            href={`/reports?report=${report.id}&build=1`}
            onClick={(e) => {
              e.preventDefault();
              navigate(`/reports?report=${report.id}&build=1`);
            }}
          >
            {t("rb.start")}
          </a>
        )
      )}
    </form>
  );
}

function RunView({ id, me }: { id: string; me: Me }) {
  const { t, locale, lang } = useI18n();
  const [run, setRun] = useState<Run | null>(null);
  const [failed, setFailed] = useState<string | null>(null);
  const [asked, setAsked] = useState<string | null>(null);

  useEffect(() => {
    getJson<Run>(`/api/reports/runs/${encodeURIComponent(id)}`)
      .then(setRun)
      .catch((e) => setFailed(e instanceof ApiError ? e.code : "NETWORK"));
  }, [id]);

  const back = (
    <a
      href="/reports"
      className="report-back"
      onClick={(e) => {
        e.preventDefault();
        navigate("/reports");
      }}
    >
      {t("rp.back")}
    </a>
  );
  if (!run) {
    return (
      <div className="page reports">
        {back}
        <h1>{t("module.reports")}</h1>
        {failed ? <p role="status">{t("rp.refused", { code: failed })}</p> : <p aria-busy="true">{t("loading")}</p>}
      </div>
    );
  }
  const watermark = t("rp.watermark", {
    name: run.requested_name ?? run.requested_by,
    id: run.requested_by,
    time: dateTime(run.requested_at, locale),
  });
  return (
    <article className="page reports report-view" aria-labelledby="report-title">
      {back}
      <header className="page-head">
        <h1 id="report-title">
          <span className="report-id">{run.report_id}</span> {run.custom_name ? <bdi>{run.custom_name}</bdi> : t(nameKey(run.report_id))}
        </h1>
        <div className="report-tools">
          {(run.export ?? "allowed") === "allowed" &&
            FORMATS.map((f) => (
              <a key={f} className="button" href={fileUrl(run.id, f, lang)} download>
                {t(`rp.download.${f}`)}
              </a>
            ))}
          <button type="button" className="quiet" onClick={() => window.print()}>
            {t("rp.print")}
          </button>
        </div>
      </header>
      {run.export === "needs_approval" &&
        (asked ? (
          <p className="outcome" role="status">
            {asked}
          </p>
        ) : (
          <ExportApproval me={me} target={run.id} params={{}} done={setAsked} />
        ))}
      <dl className="fields report-meta">
        <div>
          <dt>{t("rp.col.period")}</dt>
          <dd>
            <Period from={run.from} to={run.to} />
          </dd>
        </div>
        <div>
          <dt>{t("rp.zone")}</dt>
          <dd>{zoneName(t, run.time_zone)}</dd>
        </div>
        {run.merchant_id && (
          <div>
            <dt>{t("rp.merchant")}</dt>
            <dd>
              <bdi>{run.merchant_id}</bdi>
            </dd>
          </div>
        )}
        <div>
          <dt>{t("rp.rows")}</dt>
          <dd>{run.row_count}</dd>
        </div>
        {LAKEHOUSE.has(run.report_id) && run.generated_at && (
          <div>
            <dt>{t("rp.builtAt")}</dt>
            <dd>
              <time dateTime={run.generated_at}>{dateTime(run.generated_at, locale)}</time>
            </dd>
          </div>
        )}
        <div>
          <dt>{t("rp.keepUntil")}</dt>
          <dd>
            <bdi>{run.keep_until.slice(0, 10)}</bdi>
          </dd>
        </div>
        <div className="report-hash">
          <dt>{t("rp.hash")}</dt>
          <dd>
            <code dir="ltr">{run.sha256}</code>
          </dd>
        </div>
      </dl>
      <p className="report-watermark">{watermark}</p>
      {run.rows.length === 0 ? (
        <p>{t("rp.empty")}</p>
      ) : (
        <div className="table-scroll" tabIndex={0} role="region" aria-labelledby="report-title">
          <table className="data report-table">
            <thead>
              <tr>
                {run.columns.map((c) => (
                  <th key={c} scope="col" className={isNumeric(c) ? "num" : undefined}>
                    {t(`col.${c}` as Key) ?? c}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {run.rows.map((row, i) => (
                <tr key={i}>
                  {row.map((v, j) => {
                    const c = run.columns[j]!;
                    return (
                      <td key={c} className={isNumeric(c) ? "num" : undefined}>
                        <bdi>{CODED.has(c) && v && VALUES.has(v) ? t(`rv.${v}` as Key) : cellText(c, v, row, run.columns, locale)}</bdi>
                      </td>
                    );
                  })}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <p className="report-watermark report-watermark-print" aria-hidden="true">
        {watermark}
      </p>
    </article>
  );
}
