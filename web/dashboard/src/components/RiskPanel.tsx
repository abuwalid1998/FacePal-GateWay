// FD-02: the fraud score panel on a payment: score, band, model version and the top five
// reasons with their points. The BFF answers 403 to roles without fraud scores, and then the
// panel is not there at all, not even as a heading.
import { useEffect, useState } from "react";
import { getJson } from "../api";
import { dateTime } from "../format";
import { BAND_MARK, bandText, type Risk } from "../fraud";
import { useI18n, type Key } from "../i18n";

export function RiskPanel({ paymentId }: { paymentId: string }) {
  const { t, locale } = useI18n();
  const [risk, setRisk] = useState<Risk | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    setRisk(null);
    getJson<Risk>(`/api/payments/${encodeURIComponent(paymentId)}/risk`, undefined, ctl.signal)
      .then(setRisk)
      .catch(() => undefined);
    return () => ctl.abort();
  }, [paymentId]);

  if (!risk) return null;
  const reasons = risk.reason_details?.length
    ? risk.reason_details
    : risk.reasons.map((text) => ({
        code: "",
        text,
        points: undefined as number | undefined,
      }));
  return (
    <section className="fd-risk" aria-labelledby={`risk-${paymentId}`}>
      <h3 id={`risk-${paymentId}`}>{t("fd.riskTitle")}</h3>
      <p className={`fd-score band-${risk.band}`}>
        <span className="fd-score-n">{risk.score}</span>
        <span className="fd-score-of">{t("fd.outOf100")}</span>
        <span className="fd-band">
          <span aria-hidden="true">{BAND_MARK[risk.band]}</span> {bandText(t, risk.band)}
        </span>
        {risk.action && <span className="fd-decision">{t(`fda.${risk.action}` as Key)}</span>}
      </p>
      <ol className="fd-reasons" aria-label={t("fd.reasons")}>
        {reasons.slice(0, 5).map((r, i) => (
          <li key={`${r.code}-${i}`}>
            <span>{r.text ?? r.code}</span>
            {r.points !== undefined && <span className="num">{r.points > 0 ? `+${r.points}` : r.points}</span>}
          </li>
        ))}
      </ol>
      <p className="muted">
        {t("fd.modelVersion")} <bdi dir="ltr">{risk.model_version}</bdi>
        {risk.rules_version && (
          <>
            {", "}
            {t("fd.rulesVersion")} <bdi dir="ltr">{risk.rules_version}</bdi>
          </>
        )}
        {risk.assessed_at && (
          <>
            {", "}
            <bdi dir="ltr">{dateTime(risk.assessed_at, locale, true)}</bdi>
          </>
        )}
      </p>
    </section>
  );
}
