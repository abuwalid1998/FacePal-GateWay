// AN-07: every state has a shape as well as a colour, so the view reads without colour vision.
import type { JourneyState } from "../journey";

const PATHS: Record<JourneyState, string> = {
  in_progress: "M8 4.5a3.5 3.5 0 1 1 0 7a3.5 3.5 0 1 1 0-7z",
  completed: "M3.5 8.5l3 3l6-7",
  slow: "M8 2a6 6 0 1 1 0 12a6 6 0 1 1 0-12zM8 5v3.5l2.5 1.5",
  step_up: "M10 3a3 3 0 1 1-2.6 4.5L3 12v1.5h2V12h1.5v-1.5H8l.9-.9A3 3 0 0 1 10 3z",
  held: "M5.5 4v8M10.5 4v8",
  unknown: "M6 6a2 2 0 1 1 3 1.7c-.7.4-1 .8-1 1.6M8 11.5v.5",
  blocked: "M8 2l5 2v4c0 3-2.2 5.2-5 6c-2.8-.8-5-3-5-6V4z",
  failed: "M4 4l8 8M12 4l-8 8",
};

export function StateIcon({ state }: { state: JourneyState }) {
  return (
    <svg className="state-icon" viewBox="0 0 16 16" width="16" height="16" aria-hidden="true" focusable="false">
      <path d={PATHS[state]} fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  );
}
