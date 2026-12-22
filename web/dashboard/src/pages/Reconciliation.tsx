// Reconciliation (ADR-0037): the bank's daily runs, newest first, and the chosen run's breaks,
// each linked to its payment and the EX-07 it raised. Reached from Exceptions.
import { useEffect, useState } from "react";
import { ApiError, getJson, type Page } from "../api";
import { useI18n } from "../i18n";
import { RUN_ICON, breakKind, pick, railName, runStatus, type Break, type Run } from "../reconciliation";
import { navigate, useLocation } from "../router";

const go = (href: string) => (e: { preventDefault(): void }) => {
  e.preventDefault();
  navigate(href);
};

const runLink = (id: string) => `/exceptions/reconciliation?run=${encodeURIComponent(id)}`;

export function Reconciliation() {
  const { t } = useI18n();
  const { search } = useLocation();
  const [runs, setRuns] = useState<Run[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [state, setState] = useState<"idle" | "loading" | "failed" | "denied">("loading");
  const [reloads, setReloads] = useState(0);

  useEffect(() => {
    const ctl = new AbortController();
    setState("loading");
    getJson<Page<Run>>("/api/reconciliation/runs", { limit: "30" }, ctl.signal)
      .then((p) => {
        setRuns(p.items);
        setCursor(p.next_cursor ?? null);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (ctl.signal.aborted) return;
        setState(e instanceof ApiError && e.status === 403 ? "denied" : "failed");
      });
    return () => ctl.abort();
  }, [reloads]);

  const more = async () => {
    if (!cursor) return;
    const p = await getJson<Page<Run>>("/api/reconciliation/runs", { limit: "30", cursor });
    setRuns((r) => [...r, ...p.items]);
    setCursor(p.next_cursor ?? null);
  };

  const chosen = pick(runs, search.get("run") ?? undefined);

  if (state === "denied") {
    return (
      <div className="denied" role="alert">
        <h2>{t("notPermitted")}</h2>
        <p>{t("notPermittedHelp")}</p>
      </div>
    );
  }
  return (
    <>
      {state === "failed" && (
        <p className="notice" role="status">
          {t("failed")}{" "}
          <button type="button" className="link" onClick={() => setReloads((n) => n + 1)}>
            {t("retry")}
          </button>
        </p>
      )}
      <div className="split">
        <div className="results" aria-busy={state === "loading"}>
          <h2>{t("rc.runs")}</h2>
          {state === "idle" && runs.length === 0 ? (
            <p className="empty">{t("rc.empty")}</p>
          ) : (
            <table className="data">
              <thead>
                <tr>
                  <th scope="col">{t("rc.date")}</th>
                  <th scope="col">{t("rc.rail")}</th>
                  <th scope="col">{t("status")}</th>
                  <th scope="col" className="num">
                    {t("rc.matched")}
                  </th>
                  <th scope="col" className="num">
                    {t("rc.breaks")}
                  </th>
                </tr>
              </thead>
              <tbody>
                {runs.map((r) => (
                  <tr key={r.id} className={r.id === chosen?.id ? "selected" : undefined}>
                    <td>
                      <a href={runLink(r.id)} onClick={go(runLink(r.id))} aria-current={r.id === chosen?.id ? "page" : undefined}>
                        <bdi dir="ltr">{r.business_date}</bdi>
                      </a>
                    </td>
                    <td>{railName(t, r)}</td>
                    <td className={`run-${r.status.toLowerCase()}`}>
                      <span aria-hidden="true">{RUN_ICON[r.status]}</span> {runStatus(t, r.status)}
                    </td>
                    <td className="num">{r.matched ?? ""}</td>
                    <td className="num">{r.breaks ?? ""}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {cursor && (
            <button type="button" className="quiet more" onClick={() => void more()}>
              {t("more")}
            </button>
          )}
        </div>
        {chosen && <Breaks key={chosen.id} run={chosen} />}
      </div>
    </>
  );
}

function Breaks({ run }: { run: Run }) {
  const { t } = useI18n();
  const [items, setItems] = useState<Break[] | null>(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<Page<Break>>("/api/reconciliation/breaks", { run_id: run.id, limit: "200" }, ctl.signal)
      .then((p) => setItems(p.items))
      .catch(() => {
        if (!ctl.signal.aborted) setFailed(true);
      });
    return () => ctl.abort();
  }, [run.id]);

  return (
    <section className="detail" aria-labelledby="rc-breaks">
      <h2 id="rc-breaks">
        {t("rc.breaksOf")} <bdi dir="ltr">{run.business_date}</bdi>, {railName(t, run)}
      </h2>
      {failed && (
        <p className="notice" role="status">
          {t("failed")}
        </p>
      )}
      {items && items.length === 0 && <p className="empty">{t("rc.noBreaks")}</p>}
      {items && items.length > 0 && (
        <table className="data">
          <thead>
            <tr>
              <th scope="col">{t("rc.kind")}</th>
              <th scope="col">{t("paymentId")}</th>
              <th scope="col">{t("rc.endToEnd")}</th>
              <th scope="col">{t("rc.exception")}</th>
            </tr>
          </thead>
          <tbody>
            {items.map((b) => (
              <tr key={b.id}>
                <td>{breakKind(t, b.kind)}</td>
                <td>
                  {b.payment_id ? (
                    <a href={`/transactions/${encodeURIComponent(b.payment_id)}`} onClick={go(`/transactions/${encodeURIComponent(b.payment_id)}`)}>
                      <bdi className="id">{b.payment_id}</bdi>
                    </a>
                  ) : (
                    <span className="muted">{t("rc.notAtFacePal")}</span>
                  )}
                </td>
                <td>
                  <bdi className="id">{b.end_to_end_id ?? ""}</bdi>
                </td>
                <td>
                  {b.exception_id ? (
                    <a href={`/exceptions/${encodeURIComponent(b.exception_id)}`} onClick={go(`/exceptions/${encodeURIComponent(b.exception_id)}`)}>
                      <bdi className="id">{b.exception_id}</bdi>
                    </a>
                  ) : (
                    ""
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
}
