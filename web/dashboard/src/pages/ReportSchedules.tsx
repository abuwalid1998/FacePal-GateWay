// Scheduled reports (RP-F2, ADR-0074): the form for a new schedule and the user's own list. The
// BFF runs them with the roles the owner has at that moment and says when the next one is.
import { useEffect, useState, type FormEvent } from "react";
import { ApiError, getJson, newKey, postJson, type Me } from "../api";
import { dateTime } from "../format";
import { useI18n, type I18n, type Key } from "../i18n";
import { BY_MERCHANT, FORMATS, MERCHANT, type CatalogueItem, type CustomReport, type FileFormat } from "../reports";
import { navigate } from "../router";

export interface Schedule {
  id: string;
  report_id: string;
  custom_name?: string | null;
  frequency: "daily" | "weekly" | "monthly";
  time: string;
  weekday?: number | null;
  month_day?: number | null;
  period: (typeof PERIODS)[number];
  format: FileFormat;
  language: "en" | "ar";
  recipients: string[];
  sftp: boolean;
  status: "ACTIVE" | "STOPPED";
  stop_reason?: string | null;
  next_at: string;
  last_run_id?: string | null;
  last_outcome?: string | null;
}

interface Options {
  recipients: string[];
  sftp: boolean;
  time_zone: string;
}

const PERIODS = ["previous_day", "last_7_days", "previous_month"] as const;
const FREQUENCIES = ["daily", "weekly", "monthly"] as const;

const when = (t: I18n["t"], s: Schedule) =>
  s.frequency === "weekly"
    ? t("rs.every.weekly", { day: t(`rs.day.${s.weekday}` as Key), time: s.time })
    : s.frequency === "monthly"
      ? t("rs.every.monthly", { day: s.month_day!, time: s.time })
      : t("rs.every.daily", { time: s.time });

export function ScheduleForm({ report, custom, me, onSaved }: { report: CatalogueItem; custom?: CustomReport; me: Me; onSaved: (s: Schedule) => void }) {
  const { t, lang } = useI18n();
  const [options, setOptions] = useState<Options | null>(null);
  const [f, setF] = useState({
    frequency: "daily" as Schedule["frequency"],
    time: "07:30",
    weekday: 7,
    month_day: 1,
    period: "previous_day" as Schedule["period"],
    format: "pdf" as FileFormat,
    language: lang as Schedule["language"],
    merchant_id: "",
    recipients: [] as string[],
    sftp: false,
  });
  const [key] = useState(newKey);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    getJson<Options>("/api/reports/schedules/options", { report_id: report.id })
      .then(setOptions)
      .catch((e) => setError(t("rb.refused", { code: e instanceof ApiError ? e.code : "NETWORK" })));
  }, [report.id, t]);

  const submit = async (ev: FormEvent) => {
    ev.preventDefault();
    if (!/^([01]\d|2[0-3]):[0-5]\d$/.test(f.time)) return setError(t("rs.badTime"));
    if (f.merchant_id && !MERCHANT.test(f.merchant_id)) return setError(t("rp.badMerchant"));
    setBusy(true);
    setError(null);
    try {
      const body = {
        report_id: report.id,
        ...(custom ? { custom_id: custom.id } : {}),
        frequency: f.frequency,
        time: f.time,
        ...(f.frequency === "weekly" ? { weekday: f.weekday } : {}),
        ...(f.frequency === "monthly" ? { month_day: f.month_day } : {}),
        period: f.period,
        format: f.format,
        language: f.language,
        ...(f.merchant_id ? { merchant_id: f.merchant_id } : {}),
        recipients: f.recipients,
        sftp: f.sftp,
      };
      onSaved(await postJson<Schedule>("/api/reports/schedules", me.csrf_token, body, key));
      navigate("/reports");
    } catch (err) {
      const code = err instanceof ApiError ? err.code : "NETWORK";
      setError(code === "TOO_MANY_SCHEDULES" ? t("rs.tooMany") : t("rb.refused", { code }));
      setBusy(false);
    }
  };

  const select = <T extends string>(label: Key, value: T, from: readonly T[], text: (v: T) => string, set: (v: T) => void) => (
    <label>
      {t(label)}
      <select value={value} onChange={(e) => set(e.target.value as T)}>
        {from.map((v) => (
          <option key={v} value={v}>
            {text(v)}
          </option>
        ))}
      </select>
    </label>
  );

  return (
    <form className="run-form schedule" onSubmit={(ev) => void submit(ev)} noValidate aria-labelledby="run-title">
      <h2 id="run-title">
        {t("rs.title", { id: report.id })} {custom && <bdi>{custom.name}</bdi>}
      </h2>
      <p className="hint">{t("rs.hint")}</p>
      <fieldset>
        <legend>{t("rs.when")}</legend>
        {select("rs.frequency", f.frequency, FREQUENCIES, (v) => t(`rs.frequency.${v}`), (frequency) => setF({ ...f, frequency }))}
        {f.frequency === "weekly" && select("rs.weekday", String(f.weekday), ["1", "2", "3", "4", "5", "6", "7"], (v) => t(`rs.day.${v}` as Key), (v) => setF({ ...f, weekday: Number(v) }))}
        {f.frequency === "monthly" &&
          select("rs.monthDay", String(f.month_day), Array.from({ length: 28 }, (_, i) => String(i + 1)), (v) => v, (v) => setF({ ...f, month_day: Number(v) }))}
        <label>
          {t("rs.time")}
          <input type="time" required value={f.time} onChange={(e) => setF({ ...f, time: e.target.value })} />
        </label>
      </fieldset>
      {options && <p className="hint">{t("rs.zone", { zone: options.time_zone })}</p>}
      {select("rs.period", f.period, PERIODS, (v) => t(`rs.period.${v}`), (period) => setF({ ...f, period }))}
      {BY_MERCHANT.has(report.id) && (
        <label>
          {t("rp.merchant")}
          <input value={f.merchant_id} dir="ltr" spellCheck={false} onChange={(e) => setF({ ...f, merchant_id: e.target.value.trim() })} />
        </label>
      )}
      <fieldset>
        <legend>{t("rs.file")}</legend>
        {select("rs.format", f.format, FORMATS, (v) => t(`rp.format.${v}`), (format) => setF({ ...f, format }))}
        {select("rs.language", f.language, ["en", "ar"] as const, (v) => t(`rs.language.${v}`), (language) => setF({ ...f, language }))}
      </fieldset>
      {options && (
        <fieldset className="check-list">
          <legend>{t("rs.recipients")}</legend>
          {options.recipients.map((r) => (
            <label key={r}>
              <input
                type="checkbox"
                checked={f.recipients.includes(r)}
                onChange={() => setF({ ...f, recipients: f.recipients.includes(r) ? f.recipients.filter((x) => x !== r) : [...f.recipients, r] })}
              />{" "}
              <bdi>{r}</bdi>
            </label>
          ))}
        </fieldset>
      )}
      <p className="hint">{t("rs.recipientsHelp")}</p>
      {options?.sftp && (
        <label className="check">
          <input type="checkbox" checked={f.sftp} onChange={(e) => setF({ ...f, sftp: e.target.checked })} /> {t("rs.sftp")}
        </label>
      )}
      {error && (
        <p className="field-error" role="alert">
          {error}
        </p>
      )}
      <button type="submit" disabled={busy || !options}>
        {t("rs.save")}
      </button>
    </form>
  );
}

export function ScheduleList({ items, me, onDeleted }: { items: Schedule[]; me: Me; onDeleted: (id: string) => void }) {
  const { t, locale } = useI18n();
  const [error, setError] = useState<string | null>(null);
  const remove = async (id: string) => {
    setError(null);
    try {
      await postJson<void>(`/api/reports/schedules/${encodeURIComponent(id)}/delete`, me.csrf_token, {}, newKey());
      onDeleted(id);
    } catch (err) {
      setError(t("rb.refused", { code: err instanceof ApiError ? err.code : "NETWORK" }));
    }
  };
  const name = (s: Schedule) => s.custom_name ?? t(`rpn.${s.report_id}` as Key);
  return (
    <section aria-labelledby="schedules-title" className="report-history">
      <h2 id="schedules-title">{t("rs.own")}</h2>
      {error && (
        <p className="field-error" role="alert">
          {error}
        </p>
      )}
      <div className="table-scroll" tabIndex={0} role="region" aria-labelledby="schedules-title">
        <table className="data">
          <thead>
            <tr>
              <th scope="col">{t("rp.col.report")}</th>
              <th scope="col">{t("rs.when")}</th>
              <th scope="col">{t("rs.period")}</th>
              <th scope="col">{t("rs.sentTo")}</th>
              <th scope="col">{t("rs.next")}</th>
              <th scope="col">{t("rs.last")}</th>
              <th scope="col">
                <span className="visually-hidden">{t("rs.delete")}</span>
              </th>
            </tr>
          </thead>
          <tbody>
            {items.map((s) => (
              <tr key={s.id}>
                <td>
                  <bdi>{s.report_id}</bdi> <bdi>{name(s)}</bdi> ({t(`rp.format.${s.format}`)})
                </td>
                <td>{when(t, s)}</td>
                <td>{t(`rs.period.${s.period}`)}</td>
                <td>{[t("rs.you"), ...s.recipients, ...(s.sftp ? ["SFTP"] : [])].join(t("rs.comma"))}</td>
                <td>{s.status === "ACTIVE" ? <time dateTime={s.next_at}>{dateTime(s.next_at, locale)}</time> : t(s.stop_reason === "NOT_PERMITTED" ? "rs.stopped.NOT_PERMITTED" : "rs.stopped")}</td>
                <td>
                  {s.last_outcome === "OK" && s.last_run_id ? (
                    <a
                      href={`/reports/runs/${s.last_run_id}`}
                      onClick={(e) => {
                        e.preventDefault();
                        navigate(`/reports/runs/${s.last_run_id}`);
                      }}
                    >
                      {t("rs.openLast")}
                    </a>
                  ) : (
                    (s.last_outcome ?? "–")
                  )}
                </td>
                <td>
                  <button type="button" className="quiet" aria-label={`${t("rs.delete")} ${s.report_id} ${name(s)}`} onClick={() => void remove(s.id)}>
                    {t("rs.delete")}
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}
