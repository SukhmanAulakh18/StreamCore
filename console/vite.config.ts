import { fileURLToPath } from "node:url";
import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

const target = "http://127.0.0.1:8080";

export default defineConfig({
  plugins: [react(), tailwindcss()],
  resolve: {
    alias: {
      "@": fileURLToPath(new URL("./src", import.meta.url)),
      // The real package injects a <style> at runtime, which CSP style-src 'self' blocks.
      "react-remove-scroll": fileURLToPath(new URL("./src/lib/remove-scroll-shim.tsx", import.meta.url)),
    },
  },
  server: { proxy: { "/api": target, "/health": target, "/openapi.yaml": target } },
  preview: { proxy: { "/api": target, "/health": target, "/openapi.yaml": target } },
  build: {
    outDir: "dist",
    sourcemap: false,
    modulePreload: { polyfill: false },
    // Never inline fonts as data: URLs; the control plane's CSP (font-src via default-src 'self') blocks them.
    assetsInlineLimit: (file) => (/\.(woff2?|ttf|otf)$/.test(file) ? false : undefined),
  },
  test: {
    environment: "jsdom",
    setupFiles: ["./src/test/setup.ts"],
    css: false,
  },
});
