// TX-08 (ADR-0080): the list on the page as CSV or Excel, with its filters and columns. Above the
// bank's row limit the BFF refuses until a supervisor or a fraud manager has approved exactly this
// list (BR-11); this asks for that approval, and the same button then gives the file.
import { useState } from "react";
import { ApiError, saveFile, type Me } from "../api";
import { useI18n } from "../i18n";
import { ActionForm } from "./ActionForm";

type Format = "csv" | "xlsx";

export function ExportList({ me, filters, columns }: { me: Me; filters: Record<string, string>; columns: string[] }) {
  const { t, lang } = useI18n();
  const [busy, setBusy] = useState(false);
  const [approval, setApproval] = useState<Format | null>(null);
  const [message, setMessage] = useState<string | null>(null);

  const take = async (format: Format) => {
    setBusy(true);
    setApproval(null);
    setMessage(null);
    try {
      await saveFile("/api/payments/export", {
        ...filters,
        format,
        columns: columns.join(","),
        lang,
      });
    } catch (e) {
      const code = e instanceof ApiError ? e.code : "NETWORK";
      if (code === "EXPORT_NEEDS_APPROVAL") setApproval(format);
      else setMessage(code === "TOO_MANY_ROWS" ? t("tx.exportTooMany") : t("ex.refused", { code }));
    }
    setBusy(false);
  };

  return (
    <>
      <button type="button" className="quiet" disabled={busy} onClick={() => void take("csv")}>
        {t("tx.exportCsv")}
      </button>
      <button type="button" className="quiet" disabled={busy} onClick={() => void take("xlsx")}>
        {t("tx.exportXlsx")}
      </button>
      {busy && <span role="status">{t("tx.exporting")}</span>}
      {message && (
        <p className="notice" role="status">
          {message}
        </p>
      )}
      {approval && (
        <ExportApproval
          me={me}
          target="payments"
          params={{ format: approval, columns, filters }}
          done={(m) => {
            setMessage(m);
            setApproval(null);
          }}
          cancel={() => setApproval(null)}
        />
      )}
    </>
  );
}

/** BR-11: asks for one large file, the list above or a report run. */
export function ExportApproval({ me, target, params, done, cancel }: { me: Me; target: string; params: Record<string, unknown>; done: (m: string) => void; cancel?: () => void }) {
  const { t } = useI18n();
  return (
    <ActionForm
      me={me}
      action="export_data"
      target={target}
      params={params}
      title={t("tx.largeTitle")}
      submit={t("tx.largeAsk")}
      doneText={t("tx.largeAsk")}
      done={done}
      cancel={cancel}
    >
      {() => <p className="muted">{t("tx.largeHelp")}</p>}
    </ActionForm>
  );
}
