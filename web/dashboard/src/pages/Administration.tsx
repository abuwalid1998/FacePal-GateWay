// Administration (AD-02, AD-03, AD-05, AD-07, ADR-0045): the bank's users with each role and where
// it comes from; the roles: the BRD matrix for the standard roles and the bank's clones; the audit
// log, newest first; and the bank's settings, version by version. Every change is a proposal
// through ActionForm that a second administrator approves, offered only as `allowed_actions` lists
// it; nobody is offered a change to their own account.
import { useEffect, useState, type FormEvent } from "react";
import { ApiError, getJson, type Me } from "../api";
import {
  changeLines,
  DAYS,
  LEVELS,
  STANDARD_ROLES,
  definition,
  holidaysText,
  parseCurrencies,
  parseHolidays,
  roleChoices,
  rolesChange,
  startingGrants,
  validEvent,
  validHours,
  validLimit,
  LIMITS,
  validName,
  validRoleName,
  validSearch,
  validUser,
  validZone,
  type AdminUser,
  type AuditChange,
  type AuditEntry,
  type AuditPage,
  type BankSettings,
  type ChainCheck,
  type Day,
  type SettingsPage,
  type SettingsVersion,
  type CustomRole,
  type Level,
  type RolesPage,
  type StandardRole,
  type UsersPage,
} from "../administration";
import { ActionForm } from "../components/ActionForm";
import { NotificationRoutes } from "../components/NotificationRoutes";
import { ZONE, isoToLocal, localToIso, dateTime } from "../format";
import { useI18n, type Key } from "../i18n";
import { navigate, useLocation } from "../router";

const go = (href: string) => (e: { preventDefault(): void }) => {
  e.preventDefault();
  navigate(href);
};

type Load = "loading" | "idle" | "denied" | "failed";

function failure(e: unknown): Load {
  return e instanceof ApiError && e.status === 403 ? "denied" : "failed";
}

function Problem({ state }: { state: Load }) {
  const { t } = useI18n();
  if (state === "loading") return <p aria-busy="true">{t("loading")}</p>;
  if (state === "denied")
    return (
      <div className="denied" role="alert">
        <h2>{t("notPermitted")}</h2>
        <p>{t("ad.tabDenied")}</p>
      </div>
    );
  return (
    <p className="notice" role="status">
      {t("failed")}
    </p>
  );
}

type View = "users" | "roles" | "audit" | "settings";
const VIEWS: View[] = ["users", "roles", "audit", "settings"];

export function Administration({ me, path }: { me: Me; path: string }) {
  const { t } = useI18n();
  const sub = path.split("/")[2] as View | undefined;
  const view: View = sub && VIEWS.includes(sub) ? sub : "users";
  const tab = (to: string, v: View, key: Key) => (
    <a href={to} aria-current={view === v ? "page" : undefined} onClick={go(to)}>
      {t(key)}
    </a>
  );
  return (
    <div className="page administration">
      <header className="page-head">
        <h1>{t("module.administration")}</h1>
      </header>
      <nav className="views" aria-label={t("ad.views")}>
        {tab("/administration", "users", "ad.users")}
        {tab("/administration/roles", "roles", "ad.roles")}
        {tab("/administration/audit", "audit", "ad.audit")}
        {tab("/administration/settings", "settings", "ad.settings")}
      </nav>
      {view === "roles" ? <Roles me={me} /> : view === "audit" ? <Audit /> : view === "settings" ? <Settings me={me} /> : <Users me={me} />}
    </div>
  );
}

// AD-02 ----------------------------------------------------------------------------------------

type UserMove = {
  user: AdminUser;
  action: "change_user_roles" | "disable_user" | "enable_user";
};

function Users({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const { search } = useLocation();
  const q = search.get("q") ?? "";
  const [rows, setRows] = useState<AdminUser[]>([]);
  const [page, setPage] = useState<UsersPage | null>(null);
  const [state, setState] = useState<Load>("loading");
  const [move, setMove] = useState<UserMove | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);
  const [roleNames, setRoleNames] = useState<string[]>([...STANDARD_ROLES]);

  useEffect(() => {
    const ctl = new AbortController();
    setState("loading");
    getJson<UsersPage>("/api/admin/users", { q: validSearch(q) ? q : undefined }, ctl.signal)
      .then((p) => {
        setPage(p);
        setRows(p.items);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(failure(e));
      });
    return () => ctl.abort();
  }, [q]);

  const allowed = page?.allowed_actions ?? [];
  const mayChangeRoles = allowed.includes("change_user_roles");
  useEffect(() => {
    if (!mayChangeRoles) return;
    const ctl = new AbortController();
    getJson<RolesPage>("/api/admin/roles", undefined, ctl.signal)
      .then((r) => setRoleNames([...STANDARD_ROLES, ...r.custom.map((c) => c.name)]))
      .catch(() => undefined); // the standard roles are still offered
    return () => ctl.abort();
  }, [mayChangeRoles]);

  const more = async () => {
    if (!page?.next_cursor) return;
    const p = await getJson<UsersPage>("/api/admin/users", {
      q: validSearch(q) ? q : undefined,
      cursor: page.next_cursor,
    });
    setRows((r) => [...r, ...p.items]);
    setPage(p);
  };

  const finished = (msg: string) => {
    setOutcome(msg);
    setMove(null);
  };

  return (
    <section aria-labelledby="ad-users-title">
      <h2 id="ad-users-title" className="visually-hidden">
        {t("ad.users")}
      </h2>
      <UserSearch key={q} q={q} />
      <p className="muted">{t("ad.firstSignIn")}</p>
      {outcome && (
        <p className="outcome" role="status">
          {outcome}
        </p>
      )}
      {state !== "idle" ? (
        <Problem state={state} />
      ) : rows.length === 0 ? (
        <p className="empty">{t("ad.empty")}</p>
      ) : (
        <table className="data ad-users">
          <caption className="visually-hidden">{t("ad.usersCaption")}</caption>
          <thead>
            <tr>
              <th scope="col">{t("ad.user")}</th>
              <th scope="col">{t("ad.userRoles")}</th>
              <th scope="col">{t("status")}</th>
              <th scope="col">{t("ad.since")}</th>
              {allowed.length > 0 && (
                <th scope="col">
                  <span className="visually-hidden">{t("ad.changes")}</span>
                </th>
              )}
            </tr>
          </thead>
          <tbody>
            {rows.map((u) => {
              const toggle = u.enabled ? "disable_user" : "enable_user";
              return (
                <tr key={u.id} className={u.enabled ? undefined : "ad-off"}>
                  <th scope="row">
                    {u.name || u.username} <bdi className="id muted">{u.username}</bdi>
                    {u.self && <span className="ad-you"> {t("ad.you")}</span>}
                  </th>
                  <td>
                    {u.roles.length === 0 ? (
                      <span className="muted">{t("ad.noRoles")}</span>
                    ) : (
                      <ul className="ad-roles">
                        {u.roles.map((r) => (
                          <li key={`${r.role}-${r.source}`} className={`ad-src-${r.source}`}>
                            <bdi className="ad-role">{r.role}</bdi> <span className="muted">{t(`ad.source.${r.source}` as Key)}</span>
                          </li>
                        ))}
                      </ul>
                    )}
                  </td>
                  <td>
                    <span className={u.enabled ? "ad-on" : "ad-disabled"}>
                      <span aria-hidden="true">{u.enabled ? "✓" : "⛔"}</span> {t(u.enabled ? "ad.enabled" : "ad.disabled")}
                    </span>
                  </td>
                  <td>{u.created_at ? <time dateTime={u.created_at}>{dateTime(u.created_at, locale)}</time> : "–"}</td>
                  {allowed.length > 0 && (
                    <td>
                      <div className="ad-buttons">
                        {!u.self && mayChangeRoles && (
                          <button
                            type="button"
                            className="quiet"
                            aria-label={t("ad.changeRolesOf", {
                              name: u.name || u.username,
                            })}
                            onClick={() => setMove({ user: u, action: "change_user_roles" })}
                          >
                            {t("ad.changeRoles")}
                          </button>
                        )}
                        {!u.self && allowed.includes(toggle) && (
                          <button
                            type="button"
                            className="quiet"
                            aria-label={t(u.enabled ? "ad.disableUser" : "ad.enableUser", { name: u.name || u.username })}
                            onClick={() => setMove({ user: u, action: toggle })}
                          >
                            {t(u.enabled ? "ad.disable" : "ad.enable")}
                          </button>
                        )}
                      </div>
                    </td>
                  )}
                </tr>
              );
            })}
          </tbody>
        </table>
      )}
      {page?.next_cursor && (
        <button type="button" className="quiet" onClick={() => void more()}>
          {t("more")}
        </button>
      )}
      {move && <UserForm key={`${move.user.id}-${move.action}`} me={me} move={move} roleNames={roleNames} done={finished} cancel={() => setMove(null)} />}
    </section>
  );
}

function UserSearch({ q }: { q: string }) {
  const { t } = useI18n();
  const [text, setText] = useState(q);
  const [tried, setTried] = useState(false);
  const bad = tried && !validSearch(text.trim());
  const submit = (e: FormEvent) => {
    e.preventDefault();
    setTried(true);
    const v = text.trim();
    if (!validSearch(v)) return;
    navigate(v ? `/administration?q=${encodeURIComponent(v)}` : "/administration");
  };
  return (
    <form className="filters ad-search" role="search" aria-label={t("ad.searchLabel")} onSubmit={submit} noValidate>
      <label>
        {t("ad.search")}
        <input
          value={text}
          maxLength={64}
          autoComplete="off"
          spellCheck={false}
          aria-invalid={bad || undefined}
          aria-describedby={bad ? "ad-search-error" : undefined}
          onChange={(e) => setText(e.target.value)}
        />
      </label>
      <div className="filter-actions">
        <button type="submit">{t("ad.searchGo")}</button>
      </div>
      {bad && (
        <p id="ad-search-error" className="field-error">
          {t("ad.searchInvalid")}
        </p>
      )}
    </form>
  );
}

function UserForm({ me, move, roleNames, done, cancel }: { me: Me; move: UserMove; roleNames: string[]; done: (m: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const { user, action } = move;
  const who = user.name || user.username;
  const [grant, setGrant] = useState<string[]>([]);
  const [revoke, setRevoke] = useState<string[]>([]);
  const flip = (list: string[], set: (l: string[]) => void, r: string) => set(list.includes(r) ? list.filter((x) => x !== r) : [...list, r]);

  if (action !== "change_user_roles") {
    const enable = action === "enable_user";
    return (
      <ActionForm
        me={me}
        action={action}
        target={user.id}
        params={{}}
        title={t(enable ? "ad.enableUser" : "ad.disableUser", { name: who })}
        submit={t("ad.propose")}
        doneText={t("ad.done")}
        done={done}
        cancel={cancel}
      >
        {() => <p className="muted">{t(enable ? "ad.enableHelp" : "ad.disableHelp")}</p>}
      </ActionForm>
    );
  }

  const choices = roleChoices(user, roleNames);
  const params = rolesChange(grant, revoke);
  const box = (list: string[], set: (l: string[]) => void, r: string) => (
    <label key={r} className="check">
      <input type="checkbox" value={r} checked={list.includes(r)} onChange={() => flip(list, set, r)} /> <bdi>{r}</bdi>
    </label>
  );
  return (
    <ActionForm
      me={me}
      action={action}
      target={user.id}
      params={params}
      title={t("ad.changeRolesOf", { name: who })}
      submit={t("ad.propose")}
      doneText={t("ad.done")}
      done={done}
      cancel={cancel}
    >
      {(tried) => (
        <>
          <fieldset className="ad-choose">
            <legend>{t("ad.grant")}</legend>
            {choices.grant.map((r) => box(grant, setGrant, r))}
          </fieldset>
          <fieldset className="ad-choose">
            <legend>{t("ad.revoke")}</legend>
            {choices.revoke.length === 0 ? <p className="muted">{t("ad.nothingToRevoke")}</p> : choices.revoke.map((r) => box(revoke, setRevoke, r))}
          </fieldset>
          <p className="muted">{t("ad.directoryNote")}</p>
          {tried && params === null && <p className="field-error">{t("ad.chooseRole")}</p>}
        </>
      )}
    </ActionForm>
  );
}

// AD-03 ----------------------------------------------------------------------------------------

function LevelCell({ level, never }: { level?: string; never: boolean }) {
  const { t } = useI18n();
  if (never)
    return (
      <td className="ad-never">
        <span aria-hidden="true">⊘</span>
        <span className="visually-hidden">{t("ad.never")}</span>
      </td>
    );
  const known = level && (LEVELS as readonly string[]).includes(level);
  return (
    <td className={known ? `ad-level ad-level-${level}` : "ad-none"}>
      <span aria-hidden="true">{known ? level : "–"}</span>
      <span className="visually-hidden">{t(known ? (`ad.level.${level}` as Key) : "ad.level.none")}</span>
    </td>
  );
}

type RoleMove = { kind: "define"; role?: CustomRole } | { kind: "remove"; role: CustomRole };

function Roles({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const [data, setData] = useState<RolesPage | null>(null);
  const [state, setState] = useState<Load>("loading");
  const [move, setMove] = useState<RoleMove | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<RolesPage>("/api/admin/roles", undefined, ctl.signal)
      .then((d) => {
        setData(d);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(failure(e));
      });
    return () => ctl.abort();
  }, []);

  if (state !== "idle" || !data) return <Problem state={state} />;
  const may = data.allowed_actions.includes("change_custom_role");
  const family = (base: string) => data.standard.find((s) => s.name === base);
  const finished = (msg: string) => {
    setOutcome(msg);
    setMove(null);
  };

  return (
    <>
      <section aria-labelledby="ad-matrix-title">
        <h2 id="ad-matrix-title">{t("ad.matrixTitle")}</h2>
        <div className="ad-scroll">
          <table className="data ad-matrix">
            <caption className="visually-hidden">{t("ad.matrixCaption")}</caption>
            <thead>
              <tr>
                <th scope="col">{t("ad.permission")}</th>
                {data.standard.map((s) => (
                  <th scope="col" key={s.name}>
                    {s.name}
                  </th>
                ))}
                {data.custom.map((c) => (
                  <th scope="col" key={c.name} className="ad-custom-col">
                    {c.name}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {data.permissions.map((p) => (
                <tr key={p}>
                  <th scope="row">
                    <bdi>{p}</bdi>
                  </th>
                  {data.standard.map((s) => (
                    <LevelCell key={s.name} level={s.grants[p]} never={s.forbidden.includes(p)} />
                  ))}
                  {data.custom.map((c) => (
                    <LevelCell key={c.name} level={c.grants[p]} never={family(c.base)?.forbidden.includes(p) ?? false} />
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <dl className="ad-legend" aria-label={t("ad.legend")}>
          {LEVELS.map((l) => (
            <div key={l}>
              <dt>{l}</dt>
              <dd>{t(`ad.level.${l}` as Key)}</dd>
            </div>
          ))}
          <div>
            <dt>⊘</dt>
            <dd>{t("ad.never")}</dd>
          </div>
        </dl>
      </section>

      <section aria-labelledby="ad-custom-title">
        <div className="section-head">
          <h2 id="ad-custom-title">{t("ad.custom")}</h2>
          {may && (
            <button type="button" onClick={() => setMove({ kind: "define" })}>
              {t("ad.define")}
            </button>
          )}
        </div>
        <p className="muted">{t("ad.customHelp")}</p>
        {outcome && (
          <p className="outcome" role="status">
            {outcome}
          </p>
        )}
        {data.custom.length === 0 ? (
          <p className="empty">{t("ad.noCustom")}</p>
        ) : (
          <ul className="ad-custom">
            {data.custom.map((c) => (
              <li key={c.name}>
                <h3>
                  <bdi>{c.name}</bdi>
                </h3>
                <p>
                  {t("ad.clonedFrom")} <bdi>{c.base}</bdi>. {t("ad.definedAt")} <time dateTime={c.created_at}>{dateTime(c.created_at, locale)}</time>
                </p>
                {c.in_sign_on === false && (
                  <p className="note ad-missing">
                    <span aria-hidden="true">!</span>{" "}
                    {t("ad.notInSignOn", {
                      name: c.name,
                      group: `dashboard-${c.name.toLowerCase()}`,
                    })}
                  </p>
                )}
                <ul className="ad-grants">
                  {Object.entries(c.grants).map(([p, l]) => (
                    <li key={p}>
                      <bdi>{p}</bdi>: {(LEVELS as readonly string[]).includes(l) ? t(`ad.level.${l}` as Key) : l}
                    </li>
                  ))}
                </ul>
                {may && (
                  <p className="ad-buttons">
                    <button type="button" className="quiet" onClick={() => setMove({ kind: "define", role: c })}>
                      {t("ad.changeRole", { name: c.name })}
                    </button>
                    <button type="button" className="quiet" onClick={() => setMove({ kind: "remove", role: c })}>
                      {t("ad.removeRole", { name: c.name })}
                    </button>
                  </p>
                )}
              </li>
            ))}
          </ul>
        )}
        {move?.kind === "remove" && (
          <ActionForm
            key={`remove-${move.role.name}`}
            me={me}
            action="change_custom_role"
            target={move.role.name}
            params={{ remove: true }}
            title={t("ad.removeRole", { name: move.role.name })}
            submit={t("ad.propose")}
            doneText={t("ad.done")}
            done={finished}
            cancel={() => setMove(null)}
          >
            {() => <p className="muted">{t("ad.removeHelp")}</p>}
          </ActionForm>
        )}
        {move?.kind === "define" && <DefineRole key={move.role?.name ?? "new"} me={me} data={data} role={move.role} done={finished} cancel={() => setMove(null)} />}
      </section>
    </>
  );
}

function DefineRole({ me, data, role, done, cancel }: { me: Me; data: RolesPage; role?: CustomRole; done: (m: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const first = data.standard[0];
  const [name, setName] = useState(role?.name ?? "");
  const [baseName, setBaseName] = useState(role?.base ?? first?.name ?? "");
  const base: StandardRole | undefined = data.standard.find((s) => s.name === baseName);
  const [grants, setGrants] = useState<Record<string, Level | "">>(() => (role ? { ...(role.grants as Record<string, Level>) } : startingGrants(base)));
  const offered = data.permissions.filter((p) => !base?.forbidden.includes(p));
  const left = data.permissions.length - offered.length;
  const params = definition(name.trim(), base, grants);
  const id = "ad-define";

  return (
    <ActionForm
      me={me}
      action="change_custom_role"
      target={name.trim()}
      params={params}
      title={role ? t("ad.changeRole", { name: role.name }) : t("ad.define")}
      submit={t("ad.propose")}
      doneText={t("ad.done")}
      done={done}
      cancel={cancel}
    >
      {(tried) => (
        <>
          <label>
            {t("ad.name")}
            <input
              value={name}
              readOnly={!!role}
              maxLength={40}
              autoComplete="off"
              spellCheck={false}
              aria-invalid={(tried && !validRoleName(name.trim())) || undefined}
              aria-describedby={tried && !validRoleName(name.trim()) ? `${id}-name-error` : undefined}
              onChange={(e) => setName(e.target.value)}
            />
          </label>
          {tried && !validRoleName(name.trim()) && (
            <p id={`${id}-name-error`} className="field-error">
              {t("ad.nameInvalid")}
            </p>
          )}
          <label>
            {t("ad.clonedFrom")}
            <select
              value={baseName}
              onChange={(e) => {
                setBaseName(e.target.value);
                setGrants(startingGrants(data.standard.find((s) => s.name === e.target.value)));
              }}
            >
              {data.standard.map((s) => (
                <option key={s.name} value={s.name}>
                  {s.name}
                </option>
              ))}
            </select>
          </label>
          <fieldset className="ad-levels">
            <legend>{t("ad.grants")}</legend>
            {offered.map((p) => (
              <label key={p}>
                <bdi>{p}</bdi>
                <select value={grants[p] ?? ""} onChange={(e) => setGrants({ ...grants, [p]: e.target.value as Level | "" })}>
                  <option value="">{t("ad.level.none")}</option>
                  {LEVELS.map((l) => (
                    <option key={l} value={l}>
                      {t(`ad.level.${l}` as Key)}
                    </option>
                  ))}
                </select>
              </label>
            ))}
          </fieldset>
          {left > 0 && <p className="muted">{t("ad.left", { n: left })}</p>}
          <p className="muted">{t("ad.defineHelp")}</p>
        </>
      )}
    </ActionForm>
  );
}

// AD-05 ----------------------------------------------------------------------------------------

function Audit() {
  const { t, locale } = useI18n();
  const { search } = useLocation();
  const qs = search.toString();
  const pick = (k: string, ok: (v: string) => boolean) => {
    const v = search.get(k) ?? "";
    return v && ok(v) ? v : undefined;
  };
  const isInstant = (v: string) => !Number.isNaN(Date.parse(v));
  const query = {
    event: pick("event", validEvent),
    user: pick("user", validUser),
    from: pick("from", isInstant),
    to: pick("to", isInstant),
  };
  const [rows, setRows] = useState<AuditEntry[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [state, setState] = useState<Load>("loading");
  const [chain, setChain] = useState<ChainCheck | "failed" | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    setState("loading");
    getJson<AuditPage>("/api/audit", query, ctl.signal)
      .then((p) => {
        setRows(p.items);
        setCursor(p.next_cursor ?? null);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(failure(e));
      });
    return () => ctl.abort();
  }, [qs]); // the query is read from the URL, which qs stands for

  const more = async () => {
    if (!cursor) return;
    const p = await getJson<AuditPage>("/api/audit", { ...query, cursor });
    setRows((r) => [...r, ...p.items]);
    setCursor(p.next_cursor ?? null);
  };

  const check = async () => {
    setChain(null);
    try {
      setChain(await getJson<ChainCheck>("/api/audit/verify"));
    } catch {
      setChain("failed");
    }
  };

  return (
    <section aria-labelledby="ad-audit-title">
      <h2 id="ad-audit-title" className="visually-hidden">
        {t("ad.audit")}
      </h2>
      <AuditFilters key={qs} event={query.event ?? ""} user={query.user ?? ""} from={query.from ?? ""} to={query.to ?? ""} />
      <div className="ad-chain">
        <p className="muted">{t("ad.auditNote")}</p>
        <button type="button" className="quiet" onClick={() => void check()}>
          {t("ad.checkChain")}
        </button>
        {chain && (
          <p className={chain !== "failed" && chain.ok ? "outcome" : "notice"} role="status">
            {chain === "failed" ? t("failed") : chain.ok ? t("ad.chainOk", { n: chain.entries }) : t("ad.chainBroken", { position: chain.broken_at ?? "?" })}
          </p>
        )}
      </div>
      {state !== "idle" ? (
        <Problem state={state} />
      ) : rows.length === 0 ? (
        <p className="empty">{t("ad.auditEmpty")}</p>
      ) : (
        <div className="ad-scroll">
          <table className="data ad-audit">
            <caption className="visually-hidden">{t("ad.auditCaption")}</caption>
            <thead>
              <tr>
                <th scope="col">{t("ad.at")}</th>
                <th scope="col">{t("ad.user")}</th>
                <th scope="col">{t("ad.userRoles")}</th>
                <th scope="col">{t("ad.event")}</th>
                <th scope="col">{t("ad.object")}</th>
                <th scope="col">{t("ad.outcome")}</th>
                <th scope="col">{t("ad.address")}</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((e) => (
                <tr key={e.position}>
                  <td>
                    <time dateTime={e.at}>{dateTime(e.at, locale)}</time>
                  </td>
                  <td>
                    <bdi>{e.user_id}</bdi>
                  </td>
                  <td>
                    <bdi>{e.roles}</bdi>
                  </td>
                  <td>
                    <bdi>{e.event}</bdi>
                    {e.unmasked && (
                      <span className="ad-unmasked">
                        {" "}
                        <span aria-hidden="true">◉</span> {t("ad.unmasked")}
                      </span>
                    )}
                  </td>
                  <td>
                    <bdi className="id">{e.object}</bdi>
                    {e.change && <AuditValues change={e.change} />}
                  </td>
                  <td>
                    <bdi>{e.outcome}</bdi>
                  </td>
                  <td>{e.client_ip ? <bdi className="id">{e.client_ip}</bdi> : "–"}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {cursor && (
        <button type="button" className="quiet" onClick={() => void more()}>
          {t("more")}
        </button>
      )}
    </section>
  );
}

/** AD-05: the values a change set, folded away until asked for. */
function AuditValues({ change }: { change: AuditChange }) {
  const { t } = useI18n();
  return (
    <details className="ad-values">
      <summary>{t("ad.values")}</summary>
      <dl>
        {changeLines(change).map((l) => (
          <div key={l.name}>
            <dt>
              <bdi>{l.name}</bdi>
            </dt>
            {l.before !== undefined && (
              <dd>
                {t("ad.was")} <bdi>{l.before}</bdi>
              </dd>
            )}
            {l.after !== undefined && (
              <dd>
                {t("ad.now")} <bdi>{l.after}</bdi>
              </dd>
            )}
          </div>
        ))}
      </dl>
      {change.sha256 && <p className="muted">{t("ad.valuesLong")}</p>}
    </details>
  );
}

function AuditFilters(props: { event: string; user: string; from: string; to: string }) {
  const { t } = useI18n();
  const [event, setEvent] = useState(props.event);
  const [user, setUser] = useState(props.user);
  const [from, setFrom] = useState(isoToLocal(props.from));
  const [to, setTo] = useState(isoToLocal(props.to));
  const [tried, setTried] = useState(false);
  const badEvent = tried && !validEvent(event.trim());
  const badUser = tried && !validUser(user.trim());
  const submit = (e: FormEvent) => {
    e.preventDefault();
    setTried(true);
    if (!validEvent(event.trim()) || !validUser(user.trim())) return;
    const next = new URLSearchParams();
    if (event.trim()) next.set("event", event.trim());
    if (user.trim()) next.set("user", user.trim());
    const f = localToIso(from);
    const u = localToIso(to);
    if (f) next.set("from", f);
    if (u) next.set("to", u);
    const s = next.toString();
    navigate(s ? `/administration/audit?${s}` : "/administration/audit");
  };
  return (
    <form className="filters ad-audit-filters" role="search" aria-label={t("ad.auditFilters")} onSubmit={submit} noValidate>
      <label>
        {t("ad.event")}
        <input
          value={event}
          maxLength={40}
          autoComplete="off"
          spellCheck={false}
          aria-invalid={badEvent || undefined}
          aria-describedby={badEvent ? "ad-event-error" : undefined}
          onChange={(e) => setEvent(e.target.value)}
        />
      </label>
      <label>
        {t("ad.userId")}
        <input
          value={user}
          maxLength={80}
          autoComplete="off"
          spellCheck={false}
          aria-invalid={badUser || undefined}
          aria-describedby={badUser ? "ad-user-error" : undefined}
          onChange={(e) => setUser(e.target.value)}
        />
      </label>
      <label>
        {t("ad.from")}
        <input type="datetime-local" value={from} onChange={(e) => setFrom(e.target.value)} />
      </label>
      <label>
        {t("ad.to")}
        <input type="datetime-local" value={to} onChange={(e) => setTo(e.target.value)} />
      </label>
      <div className="filter-actions">
        <button type="submit">{t("me.apply")}</button>
      </div>
      {badEvent && (
        <p id="ad-event-error" className="field-error">
          {t("ad.eventInvalid")}
        </p>
      )}
      {badUser && (
        <p id="ad-user-error" className="field-error">
          {t("ad.userInvalid")}
        </p>
      )}
      <p className="muted ad-zone">{t("ad.bankTime", { zone: ZONE })}</p>
    </form>
  );
}

// AD-07 ----------------------------------------------------------------------------------------

type SettingsMove = { kind: "change" } | { kind: "rollback"; v: SettingsVersion };

function Settings({ me }: { me: Me }) {
  const { t, locale } = useI18n();
  const [data, setData] = useState<SettingsPage | null>(null);
  const [state, setState] = useState<Load>("loading");
  const [move, setMove] = useState<SettingsMove | null>(null);
  const [outcome, setOutcome] = useState<string | null>(null);

  useEffect(() => {
    const ctl = new AbortController();
    getJson<SettingsPage>("/api/admin/settings", undefined, ctl.signal)
      .then((d) => {
        setData(d);
        setState("idle");
      })
      .catch((e: unknown) => {
        if (!ctl.signal.aborted) setState(failure(e));
      });
    return () => ctl.abort();
  }, []);

  if (state !== "idle" || !data) return <Problem state={state} />;
  const may = data.allowed_actions.includes("change_bank_settings");
  const current = data.current;
  const finished = (msg: string) => {
    setOutcome(msg);
    setMove(null);
  };
  const days = (ds: Day[]) => ds.map((d) => t(`ad.day.${d}` as Key)).join(", ");

  return (
    <>
      <section aria-labelledby="ad-current-title" className="ad-current">
        <div className="section-head">
          <h2 id="ad-current-title">{t("ad.inForce")}</h2>
          {may && (
            <button type="button" onClick={() => setMove({ kind: "change" })}>
              {t("ad.changeSettings")}
            </button>
          )}
        </div>
        {current ? (
          <>
            <p className="muted">
              {t("ad.version", { n: current.version })} <time dateTime={current.created_at}>{dateTime(current.created_at, locale)}</time>
              {current.rolled_back_from !== undefined && `. ${t("ad.rolledBackFrom", { n: current.rolled_back_from })}`}
            </p>
            <dl className="fields ad-settings">
              <div>
                <dt>{t("ad.bankName")}</dt>
                <dd>{current.settings.name}</dd>
              </div>
              <div>
                <dt>{t("ad.timeZone")}</dt>
                <dd>
                  <bdi>{current.settings.time_zone}</bdi>
                </dd>
              </div>
              <div>
                <dt>{t("ad.currencies")}</dt>
                <dd>
                  <bdi>{current.settings.currencies.join(", ")}</bdi>
                </dd>
              </div>
              <div>
                <dt>{t("ad.businessDays")}</dt>
                <dd>{days(current.settings.business_days)}</dd>
              </div>
              <div>
                <dt>{t("ad.hours")}</dt>
                <dd>{current.settings.work_start ? <bdi dir="ltr">{`${current.settings.work_start}–${current.settings.work_end}`}</bdi> : t("ad.noHours")}</dd>
              </div>
              {LIMIT_KEYS.map((k) => (
                <div key={k}>
                  <dt>{t(`ad.${k}`)}</dt>
                  <dd>{current.settings[k] ?? LIMITS[k].first}</dd>
                </div>
              ))}
              <div>
                <dt>{t("ad.holidays")}</dt>
                <dd>
                  {current.settings.holidays.length === 0 ? (
                    t("ad.noHolidays")
                  ) : (
                    <ul className="ad-holidays">
                      {current.settings.holidays.map((h) => (
                        <li key={h.date}>
                          <bdi dir="ltr">{h.date}</bdi> {h.name}
                        </li>
                      ))}
                    </ul>
                  )}
                </dd>
              </div>
            </dl>
          </>
        ) : (
          <p className="empty">{t("ad.noSettings")}</p>
        )}
        <p className="note">{t("ad.settingsNote")}</p>
        {outcome && (
          <p className="outcome" role="status">
            {outcome}
          </p>
        )}
        {move?.kind === "change" && <SettingsForm me={me} current={current?.settings} done={finished} cancel={() => setMove(null)} />}
      </section>

      {data.history.length > 0 && (
        <section aria-labelledby="ad-history-title">
          <h2 id="ad-history-title">{t("ad.history")}</h2>
          <table className="data ad-history">
            <caption className="visually-hidden">{t("ad.historyCaption")}</caption>
            <thead>
              <tr>
                <th scope="col">{t("ad.versionCol")}</th>
                <th scope="col">{t("ad.approved")}</th>
                <th scope="col">{t("ad.bankName")}</th>
                <th scope="col">{t("ad.note")}</th>
                {may && (
                  <th scope="col">
                    <span className="visually-hidden">{t("ad.changes")}</span>
                  </th>
                )}
              </tr>
            </thead>
            <tbody>
              {data.history.map((v) => (
                <tr key={v.version}>
                  <th scope="row">{v.version}</th>
                  <td>
                    <time dateTime={v.created_at}>{dateTime(v.created_at, locale)}</time>
                  </td>
                  <td>{v.settings.name}</td>
                  <td>{v.version === current?.version ? t("ad.inForceShort") : v.rolled_back_from !== undefined ? t("ad.rolledBackFrom", { n: v.rolled_back_from }) : ""}</td>
                  {may && (
                    <td>
                      {v.version !== current?.version && (
                        <button type="button" className="quiet" onClick={() => setMove({ kind: "rollback", v })}>
                          {t("ad.rollBack", { n: v.version })}
                        </button>
                      )}
                    </td>
                  )}
                </tr>
              ))}
            </tbody>
          </table>
          {move?.kind === "rollback" && (
            <ActionForm
              key={`rollback-${move.v.version}`}
              me={me}
              action="change_bank_settings"
              target="settings"
              params={{ rollback_to: move.v.version }}
              title={t("ad.rollBack", { n: move.v.version })}
              submit={t("ad.propose")}
              doneText={t("ad.done")}
              done={finished}
              cancel={() => setMove(null)}
            >
              {() => <p className="muted">{t("ad.rollBackHelp", { n: move.v.version })}</p>}
            </ActionForm>
          )}
        </section>
      )}
      <NotificationRoutes me={me} />
    </>
  );
}

const LIMIT_KEYS = ["unmasked_views_per_day", "export_approval_rows"] as const;

function SettingsForm({ me, current, done, cancel }: { me: Me; current?: BankSettings; done: (m: string) => void; cancel: () => void }) {
  const { t } = useI18n();
  const [name, setName] = useState(current?.name ?? "");
  const [zone, setZone] = useState(current?.time_zone ?? ZONE);
  const [currencies, setCurrencies] = useState(current?.currencies.join(", ") ?? "");
  const [days, setDays] = useState<Day[]>(current?.business_days ?? []);
  const [holidays, setHolidays] = useState(holidaysText(current?.holidays ?? []));
  const [start, setStart] = useState(current?.work_start ?? "");
  const [end, setEnd] = useState(current?.work_end ?? "");
  const [limits, setLimits] = useState(() => ({
    unmasked_views_per_day: String(current?.unmasked_views_per_day ?? LIMITS.unmasked_views_per_day.first),
    export_approval_rows: String(current?.export_approval_rows ?? LIMITS.export_approval_rows.first),
  }));
  const codes = parseCurrencies(currencies);
  const hs = parseHolidays(holidays);
  const problems = {
    name: !validName(name.trim()),
    zone: !validZone(zone.trim()),
    currencies: codes === null,
    days: days.length === 0,
    holidays: hs === null,
    hours: !validHours(start, end),
    limits: LIMIT_KEYS.some((k) => !validLimit(k, limits[k])),
  };
  const params =
    Object.values(problems).some(Boolean) || !codes || !hs
      ? null
      : {
          name: name.trim(),
          time_zone: zone.trim(),
          currencies: codes,
          business_days: DAYS.filter((d) => days.includes(d)),
          holidays: hs,
          work_start: start,
          work_end: end,
          unmasked_views_per_day: Number(limits.unmasked_views_per_day),
          export_approval_rows: Number(limits.export_approval_rows),
        };
  const field = (tried: boolean, bad: boolean, id: string, message: Key) =>
    tried && bad ? (
      <p id={id} className="field-error">
        {t(message)}
      </p>
    ) : null;
  const flip = (d: Day) => setDays(days.includes(d) ? days.filter((x) => x !== d) : [...days, d]);

  return (
    <ActionForm
      me={me}
      action="change_bank_settings"
      target="settings"
      params={params}
      title={t("ad.changeSettings")}
      submit={t("ad.propose")}
      doneText={t("ad.done")}
      done={done}
      cancel={cancel}
    >
      {(tried) => (
        <>
          <label>
            {t("ad.bankName")}
            <input
              value={name}
              maxLength={80}
              aria-invalid={(tried && problems.name) || undefined}
              aria-describedby={tried && problems.name ? "ad-s-name" : undefined}
              onChange={(e) => setName(e.target.value)}
            />
          </label>
          {field(tried, problems.name, "ad-s-name", "ad.nameTextInvalid")}
          <label>
            {t("ad.timeZone")}
            <input
              value={zone}
              maxLength={60}
              autoComplete="off"
              spellCheck={false}
              aria-invalid={(tried && problems.zone) || undefined}
              aria-describedby={tried && problems.zone ? "ad-s-zone" : undefined}
              onChange={(e) => setZone(e.target.value)}
            />
          </label>
          {field(tried, problems.zone, "ad-s-zone", "ad.zoneInvalid")}
          <label>
            {t("ad.currencies")}
            <input
              value={currencies}
              maxLength={60}
              autoComplete="off"
              spellCheck={false}
              aria-invalid={(tried && problems.currencies) || undefined}
              aria-describedby={tried && problems.currencies ? "ad-s-cur" : undefined}
              onChange={(e) => setCurrencies(e.target.value)}
            />
          </label>
          {field(tried, problems.currencies, "ad-s-cur", "ad.currenciesInvalid")}
          <fieldset className="ad-choose" aria-describedby={tried && problems.days ? "ad-s-days" : undefined}>
            <legend>{t("ad.businessDays")}</legend>
            {DAYS.map((d) => (
              <label key={d} className="check">
                <input type="checkbox" checked={days.includes(d)} onChange={() => flip(d)} /> {t(`ad.day.${d}` as Key)}
              </label>
            ))}
          </fieldset>
          {field(tried, problems.days, "ad-s-days", "ad.daysInvalid")}
          {(
            [
              ["ad.workStart", start, setStart],
              ["ad.workEnd", end, setEnd],
            ] as const
          ).map(([label, value, change]) => (
            <label key={label}>
              {t(label)}
              <input
                type="time"
                value={value}
                aria-invalid={(tried && problems.hours) || undefined}
                aria-describedby={tried && problems.hours ? "ad-s-hours" : undefined}
                onChange={(e) => change(e.target.value)}
              />
            </label>
          ))}
          {field(tried, problems.hours, "ad-s-hours", "ad.hoursInvalid")}
          {LIMIT_KEYS.map((k) => {
            const bad = tried && !validLimit(k, limits[k]);
            return (
              <label key={k}>
                {t(`ad.${k}`)}
                <input
                  inputMode="numeric"
                  dir="ltr"
                  value={limits[k]}
                  maxLength={6}
                  autoComplete="off"
                  aria-invalid={bad || undefined}
                  aria-describedby={`ad-s-${k}`}
                  onChange={(e) => setLimits((l) => ({ ...l, [k]: e.target.value.trim() }))}
                />
                <span id={`ad-s-${k}`} className={bad ? "field-error" : "muted"}>
                  {t("ad.limitRange", {
                    min: LIMITS[k].min,
                    max: LIMITS[k].max,
                  })}
                </span>
              </label>
            );
          })}
          <label>
            {t("ad.holidaysField")}
            <textarea
              rows={4}
              dir="ltr"
              value={holidays}
              aria-invalid={(tried && problems.holidays) || undefined}
              aria-describedby={tried && problems.holidays ? "ad-s-hol" : undefined}
              onChange={(e) => setHolidays(e.target.value)}
            />
          </label>
          {field(tried, problems.holidays, "ad-s-hol", "ad.holidaysInvalid")}
          <p className="muted">{t("ad.settingsHelp")}</p>
        </>
      )}
    </ActionForm>
  );
}
