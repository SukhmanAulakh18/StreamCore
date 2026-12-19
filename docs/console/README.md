# StreamCore console

The console is a static single-page app (ADR-0015). In production the control plane serves the built files and `/api` from one origin; the console has no backend of its own. It talks to the REST contract in `docs/api/openapi.yaml` and is read-only: nothing in it creates topics, commits offsets or produces records.

## Stack

Vite 8, React 19, TypeScript 7, React Router 8 (client-side routes), TanStack Query 5, Tailwind CSS 4, shadcn-style components in `console/src/components/ui` built on Radix (`radix-ui`). Tests: Vitest 5, Testing Library, jsdom. All versions are pinned exactly in `console/package.json`.

## Run in development

Start the control plane on port 8080, then:

```
cd console
npm ci
npm run dev
```

Vite serves the app on http://localhost:5173 and proxies `/api` and `/health` to `http://127.0.0.1:8080`.

## Build and test

```
npm run typecheck   # tsc --noEmit (also the lint step)
npm test            # vitest run
npm run build       # tsc --noEmit, vite build, then scripts/check-csp.mjs
```

Output goes to `console/dist`. The Gradle build copies it into the control plane's static resources.

## Rules

**CSP.** The control plane sends `script-src 'self'; style-src 'self'`. The build therefore must not emit inline scripts, `<style>` elements or `style=` attributes. `scripts/check-csp.mjs` runs after every build and fails it if `dist/index.html` has any. Rules that follow from this:

- No library that injects `<style>` elements at runtime. Two were found and removed: Radix Select (replaced by a native `<select>`) and `react-remove-scroll`, used by Radix Dialog (aliased in `vite.config.ts` to `src/lib/remove-scroll-shim.tsx`, which locks scroll with a CSS class). Check new dependencies the same way: open the app under the CSP in a browser and watch the console for violations.
- Prefer Tailwind classes over `style` props. Inline `style` props set through the DOM are allowed by CSP but are not needed here.
- The app does not set `dangerouslySetInnerHTML` or event-handler attributes anywhere.

**Text-only rendering (threat T-6).** Event keys, values, header values, topic names, group ids and server messages are rendered only as React text children. Never use `dangerouslySetInnerHTML` or `innerHTML`, and never put payload text into `href`, `src` or `style`. `src/test/events.test.tsx` renders `<img onerror>` and `<script>` payloads and asserts they appear as literal text, create no elements and do not run.

**Other conventions.** Offsets, lag and counts use tabular numerals in a monospace face. Payload views show `truncated`, `redacted` and `base64` badges from the API; the console never tries to undo redaction. Light and dark themes follow `prefers-color-scheme`; colours are CSS variables in `src/index.css`. No credentials appear in URLs.

## Screens

| Route | Screen |
|---|---|
| `/` | Clusters: list, Register cluster dialog (inline 400/409/422 errors), Test connection, delete with confirmation, Load more |
| `/clusters/:clusterId` | Redirects to Topics; header with tabs Topics, Consumer groups, Live |
| `/clusters/:clusterId/topics` | Topics: debounced name search, show-internal toggle, Load more |
| `/clusters/:clusterId/topics/:topic` | Partitions, non-default configs, Browse events (partition, start mode, limit, filter, Next page, details drawer) |
| `/clusters/:clusterId/groups` | Consumer groups with state, members, total lag |
| `/clusters/:clusterId/groups/:groupId` | Members with assignments; partition lag sorted by lag |
| `/clusters/:clusterId/live` | Server-sent events: per-group lag and per-topic records/s with 60-sample sparklines |
| anything else | Not found |
