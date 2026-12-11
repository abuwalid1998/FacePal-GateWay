/// <reference types="vitest/config" />
import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// In development the BFF runs on :8080; the browser only ever talks to the BFF (ADR-0026).
export default defineConfig({
  plugins: [react()],
  server: { proxy: { "/api": "http://localhost:8080", "/auth": "http://localhost:8080" } },
  build: { sourcemap: false, assetsInlineLimit: 0 },
  test: { environment: "jsdom", include: ["test/**/*.test.{ts,tsx}"], setupFiles: ["test/setup.ts"] },
});
