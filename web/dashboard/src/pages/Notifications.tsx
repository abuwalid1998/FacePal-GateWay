// The Notification centre (NT-01, NT-03, ADR-0046): what is addressed to the user or their roles,
// newest first. Acknowledging one counts for the whole role and stops an escalation; it is a write
// with the CSRF token and a fresh Idempotency-Key. Each notification links to what it is about.
import { useCallback, useEffect, useState } from "react";
import { ApiError, getJson, newKey, postJson, type Me } from "../api";
import { dateTime } from "../format";
import { useI18n, type Key } from "../i18n";
import { SEVERITY_ICON, codeKey, safeLink, type Notification, type NotificationsPage } from "../notifications";
import { navigate, useLocation } from "../router";

export function Notifications({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const { search } = useLocation();
  const open = search.get("state") === "open";
  const [items, setItems] = useState<Notification[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [state, setState] = useState<"loading" | "idle" | "failed">("loading");
  const [said, setSaid] = useState<string | null>(null);

  const load = useCallback(
    async (cursor?: string) => {
      try {
        const page = await getJson<NotificationsPage>("/api/notifications", { state: open ? "open" : undefined, cursor });
        setItems((before) => (cursor ? [...before, ...page.items] : page.items));
        setNext(page.next_cursor ?? null);
        setState("idle");
      } catch {
        setState("failed");
      }
    },
    [open],
  );

  useEffect(() => {
    setState("loading");
    void load();
  }, [load]);

  const acknowledge = async (n: Notification) => {
    try {
      await postJson(`/api/notifications/${encodeURIComponent(n.id)}/acknowledge`, me.csrf_token, {}, newKey());
      setSaid(t("nt.acked"));
    } catch (e) {
      setSaid(t("nt.ackFailed", { code: e instanceof ApiError ? e.code : "NETWORK" }));
    }
    await load();
  };

  const view = (to: string, label: Key, current: boolean) => (
    <a
      href={to}
      aria-current={current ? "page" : undefined}
      onClick={(e) => {
        e.preventDefault();
        navigate(to);
      }}
    >
      {t(label)}
    </a>
  );

  return (
    <div className="page notifications">
      <h1>{t("module.notifications")}</h1>
      <p className="muted">{t("nt.help")}</p>
      <nav className="views" aria-label={t("nt.views")}>
        {view("/notifications", "nt.all", !open)}
        {view("/notifications?state=open", "nt.openOnly", open)}
      </nav>
      {said && <p role="status">{said}</p>}
      {state === "loading" ? (
        <p aria-busy="true">{t("loading")}</p>
      ) : state === "failed" ? (
        <p role="status">{t("failed")}</p>
      ) : items.length === 0 ? (
        <p className="empty">{t("nt.none")}</p>
      ) : (
        <ul className="nt-list" aria-label={t("nt.list")}>
          {items.map((n) => {
            const link = safeLink(n.link);
            return (
              <li key={n.id} className={`nt-item nt-${n.severity.toLowerCase()} nt-${n.state.toLowerCase()}`}>
                <p className="nt-head">
                  <span className="nt-sev">
                    <span aria-hidden="true">{SEVERITY_ICON[n.severity]}</span> {t(`nt.severity.${n.severity}` as Key)}
                  </span>
                  <span>{n.for === "you" ? t("nt.forYou") : t("nt.forRole", { role: n.for })}</span>
                  <time dateTime={n.created_at}>{dateTime(n.created_at, locale)}</time>
                </p>
                <p className="nt-text">
                  <Words text={t(codeKey(n.code), { id: "\u0000" })} id={n.object_id} />
                </p>
                <p className="nt-meta muted">
                  {n.step > 0 && <span>{t("nt.step", { n: n.step })}</span>}
                  {n.state === "OPEN" && n.ack_due_at && <span>{t("nt.ackBy", { time: dateTime(n.ack_due_at, locale) })}</span>}
                  {n.state === "ACKNOWLEDGED" && <span>{t("nt.ackedBy", { who: n.acknowledged_by ?? "" })}</span>}
                  {n.state === "RESOLVED" && <span>{t("nt.resolved")}</span>}
                </p>
                <div className="nt-buttons">
                  {link && (
                    <a
                      href={link}
                      aria-label={t("nt.open", { id: n.object_id })}
                      onClick={(e) => {
                        e.preventDefault();
                        navigate(link);
                      }}
                    >
                      {t("nt.open", { id: "" }).trim()}
                    </a>
                  )}
                  {n.state === "OPEN" && (
                    <button type="button" aria-label={t("nt.ack", { id: n.object_id })} onClick={() => void acknowledge(n)}>
                      {t("nt.ack", { id: "" }).trim()}
                    </button>
                  )}
                </div>
              </li>
            );
          })}
        </ul>
      )}
      {next && (
        <button type="button" className="quiet" onClick={() => void load(next)}>
          {t("nt.more")}
        </button>
      )}
    </div>
  );
}

/** A sentence with the object's ID in its own `<bdi>`, so Arabic text keeps a Latin ID in order. */
function Words({ text, id }: { text: string; id: string }) {
  const [before, after] = text.split("\u0000");
  return (
    <>
      {before}
      <bdi>{id}</bdi>
      {after}
    </>
  );
}
