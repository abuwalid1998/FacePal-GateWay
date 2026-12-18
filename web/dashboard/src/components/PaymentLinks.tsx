// RS-06, RS-07, EX-02 (ADR-0047): on a payment's detail, the days left to recall it, until when a
// technical reject can be retried, and the recalls and refunds linked to it. The fixes themselves
// are actions on the payment's exception; this only shows where they stand.
import type { PaymentDetail, PaymentRecall, PaymentRefund } from "../api";
import { dateTime } from "../format";
import { useI18n, type Key } from "../i18n";
import { formatAmount } from "../money";

const DAY_MS = 86_400_000;

/** Whole days left until [until], counting a part day as one; 0 once it has passed. */
export function daysLeft(until: string, now: number = Date.now()): number {
  const end = Date.parse(until);
  if (Number.isNaN(end) || end <= now) return 0;
  return Math.ceil((end - now) / DAY_MS);
}

const RECALLABLE = new Set(["CREDITED", "FINAL"]);

export function PaymentLinks({ payment, now = Date.now() }: { payment: PaymentDetail; now?: number }) {
  const { t, locale } = useI18n();
  const recalls: PaymentRecall[] = payment.recalls ?? [];
  const refunds: PaymentRefund[] = payment.refunds ?? [];
  const left = payment.recall_until ? daysLeft(payment.recall_until, now) : 0;
  const passed = RECALLABLE.has(payment.status) && payment.funding_source_type !== "card_token" && left === 0;
  if (!left && !passed && !payment.retry_until && recalls.length === 0 && refunds.length === 0) return null;
  return (
    <section className="pl" aria-labelledby="pl-title">
      <h3 id="pl-title">{t("pl.title")}</h3>
      {left > 0 && payment.recall_until && (
        <p className="pl-window">
          {t("pl.recallLeft", { days: left })} <bdi dir="ltr">{dateTime(payment.recall_until, locale)}</bdi>
        </p>
      )}
      {passed && <p className="note">{t("pl.recallPassed")}</p>}
      {payment.retry_until && (
        <p className="pl-window">
          {t("pl.retryUntil")} <bdi dir="ltr">{dateTime(payment.retry_until, locale)}</bdi>
        </p>
      )}
      {recalls.length > 0 && (
        <table className="pl-recalls">
          <caption>{t("pl.recalls")}</caption>
          <thead>
            <tr>
              <th scope="col">{t("pl.id")}</th>
              <th scope="col">{t("pl.reason")}</th>
              <th scope="col">{t("status")}</th>
              <th scope="col">{t("pl.answer")}</th>
              <th scope="col">{t("pl.requested")}</th>
            </tr>
          </thead>
          <tbody>
            {recalls.map((r) => (
              <tr key={r.id}>
                <td>
                  <bdi className="id">{r.id}</bdi>
                </td>
                <td>{r.reason_code ? t(`pl.reason.${r.reason_code}` as Key) : ""}</td>
                <td>{t(`pl.recall.${r.status}` as Key)}</td>
                <td>
                  <bdi>{r.answer_code ?? ""}</bdi>
                </td>
                <td>{r.requested_at ? <bdi dir="ltr">{dateTime(r.requested_at, locale)}</bdi> : ""}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {refunds.length > 0 && (
        <table className="pl-refunds">
          <caption>{t("pl.refunds")}</caption>
          <thead>
            <tr>
              <th scope="col">{t("pl.id")}</th>
              <th scope="col">{t("amount")}</th>
              <th scope="col">{t("status")}</th>
            </tr>
          </thead>
          <tbody>
            {refunds.map((r) => (
              <tr key={r.id}>
                <td>
                  <bdi className="id">{r.id}</bdi>
                </td>
                <td>
                  <bdi>{formatAmount(r.amount, r.currency, locale)}</bdi>
                </td>
                <td>{t(`pl.refund.${r.status}` as Key)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
}
