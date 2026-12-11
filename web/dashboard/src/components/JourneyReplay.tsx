// TX-04 and AN-01 to AN-10: one payment's journey as a dot on the six-station track, replayed at
// its recorded timings. With reduced motion the track is replaced by a step list (AN-08).
import { useEffect, useMemo, useRef, useState } from "react";
import { duration, useI18n, type Key } from "../i18n";
import {
  DEFAULT_THRESHOLDS,
  SPEEDS,
  STATIONS,
  journeyState,
  maskId,
  positionAt,
  stationTimes,
  stepBack,
  stepForward,
  timeline,
  type JourneyEvent,
  type JourneyState,
  type Station,
} from "../journey";
import { StateIcon } from "./StateIcon";

export function useReducedMotion(): boolean {
  const query = typeof window !== "undefined" && window.matchMedia ? window.matchMedia("(prefers-reduced-motion: reduce)") : null;
  const [reduced, setReduced] = useState(query?.matches ?? false);
  useEffect(() => {
    if (!query) return;
    const on = () => setReduced(query.matches);
    query.addEventListener("change", on);
    return () => query.removeEventListener("change", on);
  }, [query]);
  return reduced;
}

interface Props {
  paymentId: string;
  amountLabel: string;
  events: JourneyEvent[];
  reasonCode?: string;
  thresholds?: Partial<Record<Station, number>>;
}

export function JourneyReplay({ paymentId, amountLabel, events, reasonCode, thresholds = DEFAULT_THRESHOLDS }: Props) {
  const { t } = useI18n();
  const tl = useMemo(() => timeline(events), [events]);
  const times = useMemo(() => stationTimes(events, thresholds), [events, thresholds]);
  const state = useMemo(() => journeyState(events, reasonCode, thresholds), [events, reasonCode, thresholds]);
  const reduced = useReducedMotion();
  const [now, setNow] = useState(tl.total);
  const [playing, setPlaying] = useState(false);
  const [speed, setSpeed] = useState(1);
  const frame = useRef<number | null>(null);

  useEffect(() => setNow(tl.total), [tl]);

  useEffect(() => {
    if (!playing) return;
    let last = performance.now();
    const tick = (ts: number) => {
      const dt = (ts - last) * speed;
      last = ts;
      setNow((n) => {
        const next = Math.min(tl.total, n + dt);
        if (next >= tl.total) setPlaying(false);
        return next;
      });
      frame.current = requestAnimationFrame(tick);
    };
    frame.current = requestAnimationFrame(tick);
    return () => {
      if (frame.current !== null) cancelAnimationFrame(frame.current);
    };
  }, [playing, speed, tl.total]);

  const firstAt = new Map<Station, number>();
  for (const p of tl.points) if (!firstAt.has(p.station)) firstAt.set(p.station, p.t);
  const passed = (s: Station, i: number) => {
    const nextReached = STATIONS.slice(i + 1).find((n) => firstAt.has(n));
    const leaves = nextReached ? firstAt.get(nextReached)! : tl.total;
    return firstAt.has(s) && now >= leaves;
  };
  const stopped = state === "blocked" || state === "failed" || now >= tl.total;
  const shownState: JourneyState = now >= tl.total ? state : "in_progress";

  const play = () => {
    if (now >= tl.total) setNow(0);
    setPlaying(true);
  };

  const label = `${maskId(paymentId)}, ${amountLabel}: ${t(`state.${shownState}` as Key)}`;

  if (reduced) {
    return (
      <section className="journey" aria-label={t("journey")}>
        <p className={`journey-state state-${state}`}>
          <StateIcon state={state} /> {maskId(paymentId)}, {amountLabel}: {t(`state.${state}` as Key)}
        </p>
        <ol className="journey-steps" aria-label={t("journeySteps")}>
          {times.map((s) => (
            <li key={s.station} className={s.ms === null ? "not-reached" : s.slow ? "slow" : ""}>
              <span className="step-name">{t(`station.${s.station}` as Key)}</span>
              <span className="step-time">
                {s.ms === null ? t("notRecorded") : duration(t, s.ms)}
                {s.slow && thresholds[s.station] !== undefined ? `, ${t("slowAt", { limit: duration(t, thresholds[s.station]!) })}` : ""}
              </span>
            </li>
          ))}
        </ol>
      </section>
    );
  }

  const position = positionAt(tl, now);
  return (
    <section className="journey" aria-label={t("journey")}>
      <p className={`journey-state state-${shownState}`} aria-live="polite">
        <StateIcon state={shownState} /> {label}
      </p>
      <div className="track" role="img" aria-label={label}>
        <div className="track-line" />
        <div
          className={`dot state-${shownState}${playing ? " moving" : ""}`}
          style={{ insetInlineStart: `${(position / (STATIONS.length - 1)) * 100}%` }}
        >
          <StateIcon state={shownState} />
        </div>
        <ol className="stations">
          {STATIONS.map((s, i) => {
            const st = times[i]!;
            return (
              <li key={s} className={`station${firstAt.has(s) ? "" : " not-reached"}${stopped && passed(s, i) && st.slow ? " slow" : ""}`}>
                <span className="station-mark" />
                <span className="station-name">{t(`station.${s}` as Key)}</span>
                <span className="badge">{st.ms === null ? t("notRecorded") : passed(s, i) ? duration(t, st.ms) : ""}</span>
              </li>
            );
          })}
        </ol>
      </div>
      <div className="replay-controls">
        <button type="button" className="step" onClick={() => setNow(stepBack(tl, now))} aria-label={t("stepBack")}>
          ⏮
        </button>
        {playing ? (
          <button type="button" onClick={() => setPlaying(false)}>
            {t("pause")}
          </button>
        ) : (
          <button type="button" onClick={play}>
            {t("play")}
          </button>
        )}
        <button type="button" className="step" onClick={() => setNow(stepForward(tl, now))} aria-label={t("stepForward")}>
          ⏭
        </button>
        <label className="scrubber">
          <span className="visually-hidden">{t("position")}</span>
          <input
            type="range"
            min={0}
            max={tl.total}
            step={1}
            value={Math.round(now)}
            list={`marks-${paymentId}`}
            onChange={(e) => {
              setPlaying(false);
              setNow(Number(e.target.value));
            }}
          />
          <datalist id={`marks-${paymentId}`}>
            {[...new Set(tl.points.map((p) => p.t))].map((m) => (
              <option key={m} value={m} />
            ))}
          </datalist>
        </label>
        <output className="clock">{duration(t, Math.round(now))}</output>
        <label className="speed">
          {t("speed")}
          <select value={speed} onChange={(e) => setSpeed(Number(e.target.value))}>
            {SPEEDS.map((s) => (
              <option key={s} value={s}>
                {s}x
              </option>
            ))}
          </select>
        </label>
      </div>
    </section>
  );
}
