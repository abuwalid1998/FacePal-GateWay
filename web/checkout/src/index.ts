// checkout.js entry: window.FacePal.button(...). See README.md and ADR-0021.
import { button } from "./checkout.ts";

declare const __VERSION__: string;

const api = Object.freeze({ button, version: typeof __VERSION__ === "string" ? __VERSION__ : "dev" });
(window as unknown as { FacePal: typeof api }).FacePal = api;
