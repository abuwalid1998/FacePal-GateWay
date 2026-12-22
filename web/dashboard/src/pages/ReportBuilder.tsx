// The report builder (RP-F6, ADR-0073): columns, filters and totals over one catalogue report,
// saved under a name. The BFF checks and applies the shape; this form only offers what it accepts.
import { useState, type FormEvent } from "react";
import { ApiError, newKey, postJson, type Me } from "../api";
import { useI18n, type Key } from "../i18n";
import { FILTER_OPS, MONEY, shapeOf, type CatalogueItem, type CustomReport, type Draft, type FilterOp } from "../reports";
import { navigate } from "../router";

const flip = (list: string[], c: string) => (list.includes(c) ? list.filter((x) => x !== c) : [...list, c]);

export function ReportBuilder({ report, me, onSaved }: { report: CatalogueItem; me: Me; onSaved: (r: CustomReport) => void }) {
  const { t } = useI18n();
  const columns = report.columns ?? [];
  const summable = report.summable ?? [];
  const [d, setD] = useState<Draft>({ name: "", mode: "rows", columns, group_by: [], sums: [], filters: [] });
  const [key] = useState(newKey);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const label = (c: string) => t(`col.${c}` as Key);
  // Amounts are added up per currency, so choosing one brings the currency with it.
  const needsCurrency = columns.includes("currency") && d.sums.some((c) => MONEY.has(c));
  const groups = needsCurrency && !d.group_by.includes("currency") ? [...d.group_by, "currency"] : d.group_by;

  const submit = async (ev: FormEvent) => {
    ev.preventDefault();
    if (!d.name.trim()) return setError(t("rb.noName"));
    if (d.mode === "rows" ? d.columns.length === 0 : groups.length === 0) return setError(t("rb.noColumns"));
    if (d.filters.some((f) => !f.value.trim())) return setError(t("rb.noValue"));
    setBusy(true);
    setError(null);
    try {
      const body = { name: d.name.trim(), report_id: report.id, ...shapeOf({ ...d, group_by: groups }, columns) };
      const saved = await postJson<CustomReport>("/api/reports/custom", me.csrf_token, body, key);
      onSaved(saved);
      navigate(`/reports?report=${report.id}&custom=${saved.id}`);
    } catch (err) {
      const code = err instanceof ApiError ? err.code : "NETWORK";
      setError(code === "TOO_MANY_REPORTS" ? t("rb.tooMany") : t("rb.refused", { code }));
      setBusy(false);
    }
  };

  const boxes = (legend: Key, from: string[], chosen: string[], set: (next: string[]) => void, locked?: string) => (
    <fieldset className="check-list">
      <legend>{t(legend)}</legend>
      {from.map((c) => (
        <label key={c}>
          <input type="checkbox" checked={chosen.includes(c)} disabled={c === locked} onChange={() => set(flip(chosen, c))} /> {label(c)}
        </label>
      ))}
    </fieldset>
  );

  return (
    <form className="run-form builder" onSubmit={(ev) => void submit(ev)} noValidate aria-labelledby="run-title">
      <h2 id="run-title">{t("rb.title", { id: report.id })}</h2>
      <p className="hint">{t("rb.hint")}</p>
      <label>
        {t("rb.name")}
        <input value={d.name} maxLength={60} onChange={(e) => setD({ ...d, name: e.target.value })} />
      </label>
      <fieldset className="check-list">
        <legend>{t("rb.shows")}</legend>
        {(["rows", "totals"] as const).map((m) => (
          <label key={m}>
            <input type="radio" name="mode" checked={d.mode === m} onChange={() => setD({ ...d, mode: m })} /> {t(`rb.mode.${m}`)}
          </label>
        ))}
      </fieldset>
      {d.mode === "rows" ? (
        boxes("rb.columns", columns, d.columns, (next) => setD({ ...d, columns: next }))
      ) : (
        <>
          {boxes(
            "rb.groupBy",
            columns.filter((c) => !summable.includes(c)),
            groups,
            (next) => setD({ ...d, group_by: next }),
            needsCurrency ? "currency" : undefined,
          )}
          {needsCurrency && <p className="hint">{t("rb.currency")}</p>}
          {summable.length > 0 && boxes("rb.sums", summable, d.sums, (next) => setD({ ...d, sums: next }))}
        </>
      )}
      <fieldset className="filter-list">
        <legend>{t("rb.filters")}</legend>
        {d.filters.map((f, i) => {
          const put = (change: Partial<typeof f>) => setD({ ...d, filters: d.filters.map((x, j) => (j === i ? { ...x, ...change } : x)) });
          return (
            <div key={i} role="group" aria-label={t("rb.filterN", { n: i + 1 })}>
              <select aria-label={t("rb.filterColumn")} value={f.column} onChange={(e) => put({ column: e.target.value })}>
                {columns.map((c) => (
                  <option key={c} value={c}>
                    {label(c)}
                  </option>
                ))}
              </select>
              <select aria-label={t("rb.filterOp")} value={f.op} onChange={(e) => put({ op: e.target.value as FilterOp })}>
                {FILTER_OPS.map((o) => (
                  <option key={o} value={o}>
                    {t(`rb.op.${o}`)}
                  </option>
                ))}
              </select>
              <input aria-label={t("rb.filterValue")} dir="auto" maxLength={80} value={f.value} onChange={(e) => put({ value: e.target.value })} />
              <button type="button" className="quiet" aria-label={t("rb.removeFilter", { n: i + 1 })} onClick={() => setD({ ...d, filters: d.filters.filter((_, j) => j !== i) })}>
                {t("rb.remove")}
              </button>
            </div>
          );
        })}
        {d.filters.length < 5 && (
          <button type="button" className="quiet" onClick={() => setD({ ...d, filters: [...d.filters, { column: columns[0]!, op: "eq", value: "" }] })}>
            {t("rb.addFilter")}
          </button>
        )}
      </fieldset>
      {error && (
        <p className="field-error" role="alert">
          {error}
        </p>
      )}
      <button type="submit" disabled={busy}>
        {t("rb.save")}
      </button>
    </form>
  );
}
