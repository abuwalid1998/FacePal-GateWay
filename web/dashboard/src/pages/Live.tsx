// Live monitor (BRD LM-01 to LM-05, AN-01, AN-05 to AN-10): payments move between the six
// stations as the BFF relays gateway-v1 events. Everything is worked out in the page from the
// stream; filters never ask the server again (LM-02).
import { useEffect, useMemo, useRef, useState } from "react";
import { StateIcon } from "../components/StateIcon";
import { useReducedMotion } from "../components/JourneyReplay";
import { useI18n, type Key } from "../i18n";
import { STATIONS, maskId, type JourneyState } from "../journey";
import {
  BAND_FROM,
  Player,
  acknowledge,
  apply,
  counters,
  matches,
  needsAcknowledging,
  perSecond,
  shownState,
  sweep,
  type LiveEvent,
  type LiveFilter,
  type LivePayment,
  type LiveView,
} from "../live";
import { formatAmount } from "../money";
import { navigate } from "../router";

const TICK_MS = 200;
const LIVE_SPEEDS = [1, 0.5, 0.25] as const;
const STATES: JourneyState[] = ["in_progress", "completed", "slow", "step_up", "held", "unknown", "blocked", "failed"];

type Connection = "connecting" | "live" | "reconnecting" | "stopped";

export function Live() {
  const { t, locale } = useI18n();
  const reduced = useReducedMotion();
  const player = useRef<Player | null>(null);
  const seen = useRef<number[]>([]);
  const viewRef = useRef<LiveView>(new Map());
  const [view, setView] = useState<LiveView>(viewRef.current);
  const [now, setNow] = useState(0);
  const [connection, setConnection] = useState<Connection>("connecting");
  const [paused, setPaused] = useState(false);
  const [speed, setSpeed] = useState<number>(1);
  const [waiting, setWaiting] = useState(0);
  const [rate, setRate] = useState({ now: 0, peak: 0 });
  const [filter, setFilter] = useState<LiveFilter>({});
  const [said, setSaid] = useState("");

  useEffect(() => {
    const p = new Player(performance.now());
    player.current = p;
    const source = new EventSource("/api/events");
    source.onopen = () => setConnection("live");
    source.onerror = () => setConnection(source.readyState === EventSource.CLOSED ? "stopped" : "reconnecting");
    source.onmessage = (m: MessageEvent<string>) => {
      try {
        const e = JSON.parse(m.data) as LiveEvent;
        if (typeof e.type === "string" && typeof e.occurred_at === "string") p.push(e, performance.now());
      } catch {
        // A frame the page cannot read is skipped; the next event for that payment places it.
      }
    };
    source.addEventListener("reset", () => {
      p.clear();
      seen.current = [];
      viewRef.current = new Map();
      setView(viewRef.current);
    });
    const timer = window.setInterval(() => {
      const real = performance.now();
      const due = p.due(real);
      const clock = p.clock(real);
      let next = viewRef.current;
      for (const e of due) {
        if (e.payment_id && !next.has(e.payment_id)) seen.current.push(clock);
        next = apply(next, e, clock);
      }
      viewRef.current = sweep(next, clock);
      setView(viewRef.current);
      seen.current = seen.current.filter((at) => clock - at <= 10_000);
      const current = perSecond(seen.current, clock);
      setRate((r) => (r.now === current && r.peak >= current ? r : { now: current, peak: Math.max(r.peak, current) }));
      setWaiting(p.waiting);
      setNow(clock);
    }, TICK_MS);
    return () => {
      window.clearInterval(timer);
      source.close();
    };
  }, []);

  const shown = useMemo(() => [...view.values()].filter((p) => matches(p, filter, now)), [view, filter, now]);
  const perStation = counters(shown);
  const banded = shown.length > BAND_FROM;
  const attention = shown.filter(needsAcknowledging);

  const togglePause = () => {
    const p = player.current;
    if (!p) return;
    if (p.paused) p.resume(performance.now());
    else p.pause(performance.now());
    setPaused(p.paused);
  };
  const changeSpeed = (s: number) => {
    player.current?.setSpeed(s, performance.now());
    setSpeed(s);
  };
  const ack = (p: LivePayment) => {
    viewRef.current = acknowledge(viewRef.current, p.id);
    setView(viewRef.current);
    setSaid(t("acknowledged", { id: maskId(p.id) }));
  };

  const stateWords = (s: JourneyState) => t(`state.${s}` as Key);
  const amount = (p: LivePayment) => (p.amount && p.currency ? formatAmount(p.amount, p.currency, locale) : "");
  const open = (p: LivePayment) => navigate(`/transactions/${encodeURIComponent(p.id)}`);

  return (
    <div className="page live">
      <div className="page-head">
        <h1>{t("module.live_monitor")}</h1>
        <div className="page-tools">
          <p className={`connection connection-${connection}`} role="status">
            {paused ? t("live.paused", { n: waiting }) : t(`live.${connection}` as Key)}
          </p>
          <button type="button" className="quiet" aria-pressed={paused} onClick={togglePause}>
            {paused ? t("resume") : t("pause")}
          </button>
          <label>
            {t("speed")}
            <select value={speed} onChange={(e) => changeSpeed(Number(e.target.value))}>
              {LIVE_SPEEDS.map((s) => (
                <option key={s} value={s}>
                  {s}x
                </option>
              ))}
            </select>
          </label>
        </div>
      </div>

      <dl className="ledger">
        <div className="ledger-cell">
          <dt>{t("rateNow")}</dt>
          <dd>{rate.now.toFixed(1)}</dd>
        </div>
        <div className="ledger-cell">
          <dt>{t("ratePeak")}</dt>
          <dd>{rate.peak.toFixed(1)}</dd>
        </div>
        <div className="ledger-cell">
          <dt>{t("onScreen")}</dt>
          <dd>{shown.length}</dd>
        </div>
        <div className="ledger-cell">
          <dt>{t("waitingAck")}</dt>
          <dd className={attention.length ? "alert" : undefined}>{attention.length}</dd>
        </div>
      </dl>

      <form className="filters live-filters" onSubmit={(e) => e.preventDefault()}>
        <label>
          {t("status")}
          <select value={filter.state ?? ""} onChange={(e) => setFilter({ ...filter, state: (e.target.value || undefined) as JourneyState | undefined })}>
            <option value="">{t("anyState")}</option>
            {STATES.map((s) => (
              <option key={s} value={s}>
                {stateWords(s)}
              </option>
            ))}
          </select>
        </label>
        <label>
          {t("merchant")}
          <input value={filter.merchant ?? ""} onChange={(e) => setFilter({ ...filter, merchant: e.target.value.trim() || undefined })} />
        </label>
        <label>
          {t("amountFrom")}
          <input inputMode="decimal" pattern="\d+\.\d{2}" value={filter.amountMin ?? ""} onChange={(e) => setFilter({ ...filter, amountMin: e.target.value || undefined })} />
        </label>
        <label>
          {t("amountTo")}
          <input inputMode="decimal" pattern="\d+\.\d{2}" value={filter.amountMax ?? ""} onChange={(e) => setFilter({ ...filter, amountMax: e.target.value || undefined })} />
        </label>
        <div className="filter-actions">
          <button type="button" className="quiet" onClick={() => setFilter({})}>
            {t("clear")}
          </button>
        </div>
      </form>

      {banded && <p className="note">{t("banded")}</p>}

      <section aria-labelledby="live-track-title">
        <h2 id="live-track-title" className="visually-hidden">
          {t("journey")}
        </h2>
        <ol className="live-track">
          {STATIONS.map((s) => {
            const here = shown.filter((p) => p.station === s);
            return (
              <li key={s} className="live-station">
                <span className="station-mark" aria-hidden="true" />
                <span className="station-name">{t(`station.${s}` as Key)}</span>
                <span className="counter" aria-label={t("stationCount", { n: perStation[s], station: t(`station.${s}` as Key) })}>
                  {perStation[s]}
                </span>
                {reduced ? null : banded ? (
                  <Bands payments={here} now={now} words={stateWords} />
                ) : (
                  <ul className="live-dots" aria-label={t(`station.${s}` as Key)}>
                    {here.map((p) => {
                      const st = shownState(p, now);
                      const label = [maskId(p.id), amount(p), stateWords(st)].filter(Boolean).join(", ");
                      return (
                        <li key={`${p.id}@${s}`}>
                          <button type="button" className={`live-dot state-${st}`} aria-label={label} title={label} onClick={() => open(p)}>
                            <StateIcon state={st} />
                          </button>
                        </li>
                      );
                    })}
                  </ul>
                )}
              </li>
            );
          })}
        </ol>
        {shown.length === 0 && <p className="empty">{t("liveEmpty")}</p>}
      </section>

      {reduced && shown.length > 0 && (
        <table className="data live-table">
          <caption>{t("liveTable")}</caption>
          <thead>
            <tr>
              <th scope="col">{t("paymentId")}</th>
              <th scope="col">{t("station")}</th>
              <th scope="col">{t("status")}</th>
              <th scope="col" className="num">
                {t("amount")}
              </th>
            </tr>
          </thead>
          <tbody>
            {shown.slice(0, BAND_FROM).map((p) => {
              const st = shownState(p, now);
              return (
                <tr key={p.id}>
                  <td>
                    <a
                      href={`/transactions/${encodeURIComponent(p.id)}`}
                      onClick={(e) => {
                        e.preventDefault();
                        open(p);
                      }}
                    >
                      <bdi>{maskId(p.id)}</bdi>
                    </a>
                  </td>
                  <td>{t(`station.${p.station}` as Key)}</td>
                  <td className={`journey-state state-${st}`}>
                    <StateIcon state={st} /> {stateWords(st)}
                  </td>
                  <td className="num">
                    <bdi>{amount(p)}</bdi>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      )}

      <section className="attention" aria-labelledby="attention-title">
        <h2 id="attention-title">{t("needsAttention")}</h2>
        {attention.length === 0 ? (
          <p className="muted">{t("needsAttentionEmpty")}</p>
        ) : (
          <ul>
            {attention.map((p) => {
              const st = shownState(p, now);
              return (
                <li key={p.id} className={`state-${st}`}>
                  <span className="journey-state">
                    <StateIcon state={st} /> {stateWords(st)}
                  </span>
                  <a
                    href={`/transactions/${encodeURIComponent(p.id)}`}
                    onClick={(e) => {
                      e.preventDefault();
                      open(p);
                    }}
                  >
                    <bdi>{maskId(p.id)}</bdi>
                  </a>
                  <span>{t(`station.${p.station}` as Key)}</span>
                  <bdi className="num">{amount(p)}</bdi>
                  <span className="muted">{p.reasonCode}</span>
                  <button type="button" className="quiet" aria-label={`${t("acknowledge")} ${maskId(p.id)}`} onClick={() => ack(p)}>
                    {t("acknowledge")}
                  </button>
                </li>
              );
            })}
          </ul>
        )}
        <p className="visually-hidden" role="status">
          {said}
        </p>
      </section>
    </div>
  );
}

/** AN-06: above 200 payments, a station shows how many are in each state instead of dots. */
function Bands({ payments, now, words }: { payments: LivePayment[]; now: number; words: (s: JourneyState) => string }) {
  const by = new Map<JourneyState, number>();
  for (const p of payments) {
    const s = shownState(p, now);
    by.set(s, (by.get(s) ?? 0) + 1);
  }
  const most = Math.max(1, ...by.values());
  return (
    <ul className="bands">
      {STATES.filter((s) => by.has(s)).map((s) => (
        <li key={s} className={`band state-${s}`}>
          <StateIcon state={s} />
          <span className="band-name">{words(s)}</span>
          <span className="num">{by.get(s)}</span>
          <span className="band-bar" style={{ inlineSize: `${(100 * by.get(s)!) / most}%` }} aria-hidden="true" />
        </li>
      ))}
    </ul>
  );
}

