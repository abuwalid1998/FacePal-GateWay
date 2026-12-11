// The integration status, asked of the BFF every 30 seconds (IN-01). The last answer stays on
// screen when a refresh fails, marked as stale.
import { useCallback, useEffect, useState } from "react";
import { getJson } from "./api";
import { REFRESH_MS, type StatusPage } from "./integrations";

export function useStatus(enabled: boolean) {
  const [page, setPage] = useState<StatusPage | null>(null);
  const [stale, setStale] = useState(false);
  const load = useCallback(async () => {
    try {
      setPage(await getJson<StatusPage>("/api/integrations/status"));
      setStale(false);
    } catch {
      setStale(true);
    }
  }, []);
  useEffect(() => {
    if (!enabled) return;
    void load();
    const id = window.setInterval(() => void load(), REFRESH_MS);
    return () => window.clearInterval(id);
  }, [enabled, load]);
  return { page, stale, reload: load };
}
