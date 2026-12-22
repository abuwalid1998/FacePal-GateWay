// TX-07 (ADR-0081): notes on a payment, each with at most one PDF or text file. The BFF gives them
// only to roles that see the customer unmasked; for anyone else this section is not there. The
// author can correct a note for 15 minutes; the BFF says until when.
import { useEffect, useState, type FormEvent } from "react";
import { ApiError, getJson, newKey, postJson, saveFile, type Me } from "../api";
import { dateTime, shortTime } from "../format";
import { useI18n, type Key } from "../i18n";

export interface PaymentNote {
  id: string;
  author_id: string;
  author_name?: string;
  text: string;
  created_at: string;
  edited_at?: string;
  editable_until?: string;
  file?: { name: string; size: number; sha256: string };
}

const MAX_FILE = 1_000_000;

/** The refusals a person can do something about; any other shows its code. */
const SAID: Record<string, Key> = {
  CARD_NUMBER: "note.cardNumber",
  FILE_TOO_LARGE: "note.fileRules",
  INVALID_FILE: "note.fileRules",
  INVALID_FILE_NAME: "note.fileRules",
  NOTE_FIXED: "note.fixed",
};

const base64 = (f: File) =>
  new Promise<string>((resolve, reject) => {
    const r = new FileReader();
    r.onload = () => resolve(String(r.result).split(",")[1] ?? "");
    r.onerror = () => reject(new Error("unreadable"));
    r.readAsDataURL(f);
  });

export function PaymentNotes({ me, paymentId }: { me: Me; paymentId: string }) {
  const { t, locale } = useI18n();
  const [notes, setNotes] = useState<PaymentNote[] | null>(null);
  const [failed, setFailed] = useState(false);
  const [editing, setEditing] = useState<string | null>(null);
  const [adding, setAdding] = useState(false);
  const [fileError, setFileError] = useState<string | null>(null);
  const path = `/api/payments/${encodeURIComponent(paymentId)}/notes`;

  useEffect(() => {
    const ctl = new AbortController();
    getJson<{ items: PaymentNote[] }>(path, undefined, ctl.signal)
      .then((r) => setNotes(r.items))
      .catch((e: Error) => {
        if (e.name !== "AbortError" && !(e instanceof ApiError && e.status === 403)) setFailed(true);
      });
    return () => ctl.abort();
  }, [path]);

  if (failed) return <p className="notice">{t("note.failed")}</p>;
  if (!notes) return null;
  const saved = (n: PaymentNote) => {
    setNotes((all) => (all!.some((x) => x.id === n.id) ? all!.map((x) => (x.id === n.id ? n : x)) : [...all!, n]));
    setAdding(false);
    setEditing(null);
  };

  return (
    <section className="payment-notes" aria-labelledby="notes-title">
      <h3 id="notes-title">{t("note.title")}</h3>
      {notes.length === 0 && !adding && <p className="muted">{t("note.none")}</p>}
      {notes.length > 0 && (
        <ul>
          {notes.map((n) => (
            <li key={n.id}>
              <p className="muted">
                <bdi>{n.author_name ?? n.author_id}</bdi>,{" "}
                <time dateTime={n.created_at} title={dateTime(n.created_at, locale)}>
                  {shortTime(n.created_at, locale)}
                </time>
                {n.edited_at && `. ${t("note.edited")}`}
              </p>
              {editing === n.id ? (
                <NoteForm me={me} path={`${path}/${n.id}/edit`} text={n.text} title={t("note.correct")} submit={t("note.saveCorrection")} done={saved} cancel={() => setEditing(null)} />
              ) : (
                <p className="note-text" dir="auto">
                  {n.text}
                </p>
              )}
              {n.file && (
                <button
                  type="button"
                  className="link"
                  onClick={() => {
                    setFileError(null);
                    saveFile(`${path}/${n.id}/file`).catch((e: unknown) => setFileError(e instanceof ApiError ? e.code : "NETWORK"));
                  }}
                >
                  {t("note.download")} <bdi>{n.file.name}</bdi>
                </button>
              )}
              {n.editable_until && editing !== n.id && (
                <button type="button" className="link" onClick={() => setEditing(n.id)}>
                  {t("note.correctUntil", { time: shortTime(n.editable_until, locale) })}
                </button>
              )}
            </li>
          ))}
        </ul>
      )}
      {fileError && (
        <p className="notice" role="alert">
          {t("ex.refused", { code: fileError })}
        </p>
      )}
      {adding ? (
        <NoteForm me={me} path={path} title={t("note.add")} submit={t("note.save")} withFile done={saved} cancel={() => setAdding(false)} />
      ) : (
        <button type="button" className="quiet" onClick={() => setAdding(true)}>
          {t("note.add")}
        </button>
      )}
    </section>
  );
}

function NoteForm({
  me,
  path,
  text: first = "",
  title,
  submit,
  withFile = false,
  done,
  cancel,
}: {
  me: Me;
  path: string;
  text?: string;
  title: string;
  submit: string;
  withFile?: boolean;
  done: (n: PaymentNote) => void;
  cancel: () => void;
}) {
  const { t } = useI18n();
  const [text, setText] = useState(first);
  const [file, setFile] = useState<File | null>(null);
  const [key] = useState(newKey);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const send = async (ev: FormEvent) => {
    ev.preventDefault();
    if (!text.trim()) return setError(t("note.empty"));
    if (file && (file.size > MAX_FILE || !/\.(pdf|txt)$/i.test(file.name))) return setError(t("note.fileRules"));
    setBusy(true);
    setError(null);
    try {
      done(await postJson<PaymentNote>(path, me.csrf_token, { text: text.trim(), ...(file ? { file_name: file.name, file: await base64(file) } : {}) }, key));
    } catch (e) {
      const code = e instanceof ApiError ? e.code : "NETWORK";
      setError(SAID[code] ? t(SAID[code]) : t("ex.refused", { code }));
      setBusy(false);
    }
  };

  return (
    <form className="fix-form fd-form" onSubmit={(ev) => void send(ev)} noValidate aria-label={title}>
      <label>
        {t("note.text")}
        <textarea required rows={3} maxLength={2000} dir="auto" value={text} aria-describedby="note-help" onChange={(e) => setText(e.target.value)} />
      </label>
      <p id="note-help" className="muted">
        {t("note.help")}
      </p>
      {withFile && (
        <label>
          {t("note.file")}
          <input type="file" accept=".pdf,.txt" aria-describedby="note-file-help" onChange={(e) => setFile(e.target.files?.[0] ?? null)} />
          <span id="note-file-help" className="muted">
            {t("note.fileRules")}
          </span>
        </label>
      )}
      {error && (
        <p className="field-error" role="alert">
          {error}
        </p>
      )}
      <div className="filter-actions">
        <button type="submit" disabled={busy}>
          {submit}
        </button>
        <button type="button" className="quiet" onClick={cancel}>
          {t("ex.cancel")}
        </button>
      </div>
    </form>
  );
}
