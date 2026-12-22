// The shell: who is signed in, the menu their roles open (BRD 'Dashboard map'), the language,
// and the page for the URL. Every page has a link (CM-03); a page the roles do not open says so.
import { useEffect, useMemo, useState } from "react";
import { ApiError, getJson, type Me } from "./api";
import { setZone } from "./format";
import { I18nContext, i18n, useI18n as i18nFromContext, type Lang } from "./i18n";
import { GROUPS, groupKey, moduleKey, moduleOf, visible } from "./modules";
import { HealthStrip } from "./components/HealthStrip";
import { Administration } from "./pages/Administration";
import { Customers } from "./pages/Customers";
import { Merchants } from "./pages/Merchants";
import { Notifications } from "./pages/Notifications";
import { Exceptions } from "./pages/Exceptions";
import { FaceChecks } from "./pages/FaceChecks";
import { Fraud } from "./pages/Fraud";
import { Integrations } from "./pages/Integrations";
import { Live } from "./pages/Live";
import { Overview } from "./pages/Overview";
import { Reports } from "./pages/Reports";
import { Transactions } from "./pages/Transactions";
import { navigate, useLocation } from "./router";
import { POLL_MS, type Summary } from "./notifications";

const LANG_KEY = "facepal.dashboard.lang";

export function App() {
  const [lang, setLang] = useState<Lang>(() => (window.localStorage.getItem(LANG_KEY) === "ar" ? "ar" : "en"));
  const text = useMemo(() => i18n(lang), [lang]);
  const [me, setMe] = useState<Me | null>(null);
  const [signedOut, setSignedOut] = useState(false);
  const [failed, setFailed] = useState(false);
  const { path } = useLocation();

  useEffect(() => {
    document.documentElement.lang = lang;
    document.documentElement.dir = text.dir;
    document.title = text.t("appName");
    window.localStorage.setItem(LANG_KEY, lang);
  }, [lang, text]);

  useEffect(() => {
    getJson<Me>("/api/me")
      .then((m) => {
        setZone(m.time_zone);
        setMe(m);
      })
      .catch((e) => (e instanceof ApiError && e.status === 401 ? setSignedOut(true) : setFailed(true)));
  }, []);

  const mods = me ? visible(me.modules) : [];
  const summary = useSummary(me?.modules.includes("notifications") ?? false);
  useEffect(() => {
    if (me && path === "/" && mods[0]) navigate(mods[0].path);
  }, [me, path, mods]);

  const t = text.t;
  const switchLang = (
    <button type="button" className="quiet lang" lang={lang === "en" ? "ar" : "en"} title={t("languageName")} onClick={() => setLang(lang === "en" ? "ar" : "en")}>
      {t("language")}
    </button>
  );

  if (signedOut || failed || !me) {
    return (
      <I18nContext.Provider value={text}>
        <main className="gate" id="main">
          <h1>{t("appName")}</h1>
          {signedOut ? (
            <>
              <p>{t("signedOut")}</p>
              <a className="button" href="/auth/login">
                {t("signIn")}
              </a>
            </>
          ) : failed ? (
            <p role="status">{t("failed")}</p>
          ) : (
            <p aria-busy="true">{t("loading")}</p>
          )}
          {switchLang}
        </main>
      </I18nContext.Provider>
    );
  }

  const current = moduleOf(path);
  const permitted = current !== undefined && mods.includes(current);
  let page;
  if (!current) page = null;
  else if (!permitted) page = <Denied />;
  else if (current.id === "overview") page = <Overview exceptions={me.modules.includes("exceptions")} />;
  else if (current.id === "live_monitor") page = <Live />;
  else if (current.id === "transactions") {
    const id = path.split("/")[2];
    page = <Transactions userId={me.user_id} paymentId={id ? decodeURIComponent(id) : undefined} customers={me.modules.includes("customers")} me={me} />;
  } else if (current.id === "face_recognition") page = <FaceChecks me={me} path={path} />;
  else if (current.id === "fraud_centre") page = <Fraud me={me} path={path} />;
  else if (current.id === "customers") page = <Customers me={me} path={path} />;
  else if (current.id === "merchants") page = <Merchants me={me} path={path} />;
  else if (current.id === "exceptions") page = <Exceptions me={me} path={path} />;
  else if (current.id === "integrations") page = <Integrations me={me} />;
  else if (current.id === "reports") page = <Reports me={me} path={path} />;
  else if (current.id === "administration") page = <Administration me={me} path={path} />;
  else if (current.id === "notifications") page = <Notifications me={me} />;
  else page = <NotBuilt title={t(moduleKey(current))} />;

  return (
    <I18nContext.Provider value={text}>
      <a className="skip" href="#main">
        {t("skipToContent")}
      </a>
      <div className="shell">
        <nav className="menu" aria-label={t("menu")}>
          <p className="brand">FacePal</p>
          {GROUPS.filter((g) => mods.some((m) => m.group === g)).map((g) => (
            <div key={g} className="menu-group">
              <h2 id={`group-${g}`}>{t(groupKey(g))}</h2>
              <ul aria-labelledby={`group-${g}`}>
                {mods
                  .filter((m) => m.group === g)
                  .map((m) => (
                    <li key={m.id}>
                      <a
                        href={m.path}
                        aria-current={current?.id === m.id ? "page" : undefined}
                        onClick={(e) => {
                          e.preventDefault();
                          navigate(m.path);
                        }}
                      >
                        {t(moduleKey(m))}
                        {m.id === "notifications" && summary && summary.open > 0 && (
                          <>
                            <span className={`nt-count${summary.critical > 0 ? " critical" : ""}`} aria-hidden="true">
                              {summary.open}
                            </span>
                            <span className="visually-hidden">{countWords(t, summary)}</span>
                          </>
                        )}
                      </a>
                    </li>
                  ))}
              </ul>
            </div>
          ))}
          <div className="menu-foot">
            <p className="who">{me.display_name ?? me.user_id}</p>
            {switchLang}
            <button type="button" className="quiet" onClick={() => void signOut(me.csrf_token)}>
              {t("signOut")}
            </button>
          </div>
        </nav>
        <main id="main" tabIndex={-1}>
          {me.modules.includes("integrations") && current?.id !== "integrations" && <HealthStrip />}
          {page}
        </main>
      </div>
    </I18nContext.Provider>
  );
}

/** Ends the BFF session (CSRF header required), then the identity provider's, if it has one. */
async function signOut(csrf: string) {
  const r = await fetch("/auth/logout", { method: "POST", credentials: "same-origin", headers: { "X-CSRF-Token": csrf } });
  const body = (await r.json().catch(() => ({}))) as { logout_url?: string | null };
  window.location.assign(body.logout_url ?? "/");
}

/** NT-01: the open count, asked every few seconds while the roles open the Notification centre. */
function useSummary(on: boolean): Summary | null {
  const [summary, setSummary] = useState<Summary | null>(null);
  useEffect(() => {
    if (!on) return;
    let live = true;
    const ask = () =>
      getJson<Summary>("/api/notifications/summary")
        .then((s) => live && setSummary(s))
        .catch(() => undefined);
    void ask();
    const timer = window.setInterval(() => void ask(), POLL_MS);
    return () => {
      live = false;
      window.clearInterval(timer);
    };
  }, [on]);
  return summary;
}

/** Read after the link's name by a screen reader; the badge itself is hidden from it. */
function countWords(t: ReturnType<typeof i18n>["t"], s: Summary): string {
  return s.critical > 0 ? t("nt.menuCount", { open: s.open, critical: s.critical }) : t("nt.menuOpen", { open: s.open });
}

function Denied() {
  const { t } = i18nFromContext();
  return (
    <div className="page denied" role="alert">
      <h1>{t("notPermitted")}</h1>
      <p>{t("notPermittedHelp")}</p>
    </div>
  );
}

function NotBuilt({ title }: { title: string }) {
  const { t } = i18nFromContext();
  return (
    <div className="page">
      <h1>{title}</h1>
      <p className="empty">{t("notBuilt")}</p>
    </div>
  );
}
