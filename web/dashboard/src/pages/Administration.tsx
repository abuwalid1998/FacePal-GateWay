// Administration (AD-02, AD-03, ADR-0045): the bank's users with each role and where it comes from,
// and the roles: the BRD matrix for the standard roles and the bank's clones. Every change is a
// proposal through ActionForm that a second administrator approves, offered only as
// `allowed_actions` lists it; nobody is offered a change to their own account.
import { useEffect, useState, type FormEvent } from "react";
import { ApiError, getJson, type Me } from "../api";
import {
  LEVELS,
  STANDARD_ROLES,
  definition,
  roleChoices,
  rolesChange,
  startingGrants,
  validRoleName,
  validSearch,
  type AdminUser,
  type CustomRole,
  type Level,
  type RolesPage,
  type StandardRole,
  type UsersPage,
} from "../administration";
import { ActionForm } from "../components/ActionForm";
import { dateTime } from "../format";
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
        <p>{t("notPermittedHelp")}</p>
      </div>
    );
  return (
    <p className="notice" role="status">
      {t("failed")}
    </p>
  );
}

type View = "users" | "roles";

export function Administration({ me, path }: { me: Me; path: string }) {
  const { t } = useI18n();
  const view: View = path.split("/")[2] === "roles" ? "roles" : "users";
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
      </nav>
      {view === "roles" ? <Roles me={me} /> : <Users me={me} />}
    </div>
  );
}

// AD-02 ----------------------------------------------------------------------------------------

type UserMove = { user: AdminUser; action: "change_user_roles" | "disable_user" | "enable_user" };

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
    const p = await getJson<UsersPage>("/api/admin/users", { q: validSearch(q) ? q : undefined, cursor: page.next_cursor });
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
                            aria-label={t("ad.changeRolesOf", { name: u.name || u.username })}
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
                    <span aria-hidden="true">!</span> {t("ad.notInSignOn", { name: c.name, group: `dashboard-${c.name.toLowerCase()}` })}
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
