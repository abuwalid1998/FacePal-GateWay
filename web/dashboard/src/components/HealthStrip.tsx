// The health strip (BRD "Overview", IN-01): on every page, one line that says whether every
// measured connection is operational, and names the ones that are not, worst first.
import { useI18n } from "../i18n";
import { ICON, reasonText, serviceName, stateName, troubled } from "../integrations";
import { navigate } from "../router";
import { useStatus } from "../useStatus";

export function HealthStrip() {
  const { t } = useI18n();
  const { page } = useStatus(true);
  if (!page) return null;
  const bad = troubled(page.items);
  return (
    <aside className={`health-strip${bad.length ? " troubled" : ""}`} aria-label={t("health.label")}>
      <p role="status">
        {bad.length === 0 ? (
          <>
            <span className="state-icon" aria-hidden="true">
              {ICON.OPERATIONAL}
            </span>{" "}
            {t("health.allGood")}
          </>
        ) : (
          bad.map((s) => (
            <span key={s.service} className={`health-item istate-${s.state.toLowerCase()}`}>
              <span className="state-icon" aria-hidden="true">
                {ICON[s.state]}
              </span>{" "}
              {t("health.item", { service: serviceName(t, s.service), state: stateName(t, s) })}
              {s.state_reason ? `, ${reasonText(t, s)}` : ""}
            </span>
          ))
        )}
      </p>
      <a
        href="/integrations"
        onClick={(e) => {
          e.preventDefault();
          navigate("/integrations");
        }}
      >
        {t("health.open")}
      </a>
    </aside>
  );
}
