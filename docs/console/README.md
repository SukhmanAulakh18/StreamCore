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
| `/login` | Email and password. `next` (same-origin path only) says where to go afterwards. 401 "Wrong email or password", 429 "Too many attempts, try again in N s" (from `Retry-After`) |
| `/register` | Display name, email, password (12 to 128 characters, server field errors shown inline). `?invite=<token>` sends the token with the request. 403 explains that registration is closed and an invite link is needed |
| `/invite/:token` | Workspace name, role and expiry from `GET /invites/{token}`. Signed in: Join (accept). Signed out: links to register (token carried) and login (`next` back to the invite) |
| `/account` | Display name and email, change password, sign out |
| `/` | Redirects to the last used workspace, else the first membership; with none, a "Create your first workspace" form |
| `/w/:ws` | Clusters: list with security protocol and credential summary, Register, Edit (PATCH), Test connection, delete with confirmation, Load more |
| `/w/:ws/clusters/:clusterId` | Redirects to Topics; header with tabs Topics, Consumer groups, Live |
| `/w/:ws/clusters/:clusterId/topics` and `/topics/:topic` | Topics (debounced search, show-internal toggle); partitions, non-default configs, Browse events |
| `/w/:ws/clusters/:clusterId/groups` and `/groups/:groupId` | Consumer groups; members with assignments and partition lag |
| `/w/:ws/clusters/:clusterId/live` | Server-sent events: per-group lag and per-topic records/s with sparklines |
| `/w/:ws/members` | Name, email, role, joined. Admins change roles (the owner option only for owners) and remove members with confirmation; a last-owner 409 is explained |
| `/w/:ws/invites` | Open invites (role, note, created by, expires), create, revoke |
| `/w/:ws/api-keys` | Keys (name, prefix, role, created by, created, expires, last used, revoked badge), create, revoke with confirmation |
| `/w/:ws/audit` | Newest-first events (time, actor, action, target, details), action filter, Load older events, Verify chain (ok, number checked, first broken id) |
| `/clusters/...` | Phase 3 URLs: redirect to `/w/local/clusters/...` |
| anything else | Not found |

The header holds the workspace switcher (memberships from `GET /me`, Create workspace with the slug pattern `^[a-z0-9][a-z0-9-]{2,39}$`), the caller's role badge, the workspace navigation and the user menu. The role decides which navigation items and buttons are shown: Members is visible to every member; Invites, API keys and Audit to admin and above; Register, Edit and Delete cluster to admin and above. This is a convenience only. The server is the authority, and every 403 is rendered as a clear message.

## Auth flow

1. On boot the console calls `GET /api/v1/me`. A 401 sends the user to `/login?next=<current path>`.
2. Login and register return the same `Me` document (user and workspaces), which is cached; the console then goes to `next` or `/`.
3. The session is the HttpOnly `SC_SESSION` cookie set by the server; scripts never see it. Every request uses `credentials: 'same-origin'`.
4. A 401 from any other call (not login, register, invite lookup or the boot `/me`) notifies the auth bridge, which navigates to `/login?next=<current path>`. Sign out calls `POST /auth/logout`, clears the query cache and the remembered workspace.

**CSRF.** Every POST, PATCH and DELETE sends `X-XSRF-TOKEN` with the value of the `XSRF-TOKEN` cookie, read from `document.cookie` at request time so a rotated token is picked up. GET requests do not send it.

**`next` validation.** `safeNext` (in `src/api/session.ts`) accepts only a path that starts with a single `/`. It rejects `//host`, absolute URLs, `javascript:`, backslashes and control characters; anything rejected is dropped and the user lands on `/`.

**Browser storage.** `localStorage` holds exactly one key, `streamcore.lastWorkspace`, containing the slug of the last workspace used. Nothing else is stored: no tokens, keys, invites or passwords. Passwords are cleared from state after login and are never in a URL or a log.

## Show-once secrets

An invite URL and an API key are returned by the server once. The console shows each in a read-only field with a Copy button and a warning that it will not be shown again. The value lives only in the state of the open dialog: the create calls are plain async functions, not query-cache mutations, so nothing keeps the response afterwards, and closing the dialog unmounts the component that holds it. The list calls never return secrets, so after closing, the value is gone from the page. Tests assert this and that no `sc_` value reaches `localStorage` or `sessionStorage`.

## Cluster credentials

The cluster form offers security protocol PLAINTEXT, SSL, SASL_PLAINTEXT and SASL_SSL. SASL protocols show mechanism, username and password; SSL protocols show optional textareas for a CA, client certificate, client key (masked) and key password. Credentials are write-only: on edit the form shows the server's `credentialSummary` (for example "SASL SCRAM-SHA-512 as user x, custom CA") with Replace credentials and Remove credentials, never the stored values. Edit sends only changed fields in a PATCH; replacing sends `credentials`, removing sends `clearCredentials: true`. Secret inputs are `type=password` with `autocomplete="off"`, are never prefilled, and are dropped from state when the dialog closes. Server errors, including a 400 for credentials while the backend does not support them yet, appear inline.
