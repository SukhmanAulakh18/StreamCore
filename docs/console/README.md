# StreamCore console

The console is a static single-page app (ADR-0015). In production the control plane serves the built files and `/api` from one origin; the console has no backend of its own. It talks to the REST contract in `docs/api/openapi.yaml` and is read-only: nothing in it creates topics, commits offsets or produces records.

## Stack

Vite 8, React 19, TypeScript 7, React Router 8 (client-side routes), TanStack Query 5, Tailwind CSS 4, shadcn-style components in `console/src/components/ui` built on Radix (`radix-ui`), lucide-react icons, visx (`@visx/shape`, `@visx/scale`, `@visx/curve`) for charts, Geist and Geist Mono fonts. Tests: Vitest 5, Testing Library, jsdom. All versions are pinned exactly in `console/package.json`.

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

**CSP.** The control plane sends `script-src 'self'; style-src 'self'`. The build therefore must not emit inline scripts, `<style>` elements or `style=` attributes. Fonts fall under `default-src 'self'`, so they must not be inlined as `data:` URLs either; `vite.config.ts` keeps font files out of Vite's asset inlining. `scripts/check-csp.mjs` runs after every build and fails it if `dist/index.html` has any inline script, style or handler, or if the built CSS embeds a `data:` font. Rules that follow from this:

- No library that injects `<style>` elements at runtime. Two were found and removed: Radix Select (replaced by a native `<select>`) and `react-remove-scroll`, used by Radix Dialog (aliased in `vite.config.ts` to `src/lib/remove-scroll-shim.tsx`, which locks scroll with a CSS class). Check new dependencies the same way: open the app under the CSP in a browser and watch the console for violations.
- Prefer Tailwind classes over `style` props. Inline `style` props set through the DOM are allowed by CSP. The one use is the width of the replay progress bar, which is a computed percentage; it was checked in a browser under the real CSP with no violations.
- The app does not set `dangerouslySetInnerHTML` or event-handler attributes anywhere.

**Text-only rendering (threat T-6).** Event keys, values, header values, topic names, group ids and server messages are rendered only as React text children. Never use `dangerouslySetInnerHTML` or `innerHTML`, and never put payload text into `href`, `src` or `style`. `src/test/events.test.tsx` renders `<img onerror>` and `<script>` payloads and asserts they appear as literal text, create no elements and do not run.

**Other conventions.** Offsets, lag and counts use tabular numerals (the `.num` class). Payload views show `truncated`, `redacted` and `base64` badges from the API; the console never tries to undo redaction. Light and dark themes follow `prefers-color-scheme`; colours are CSS variables in `src/index.css`. No credentials appear in URLs.

## Design system

- **Colour.** One accent (signal teal: `#0b756e` light, `#3cc6b6` dark) plus semantic tokens for ok, warn and danger. Sandbox is blue (`--sandbox`) and production is red, so the two can never be confused with a warning. Neutrals are slightly teal-tinted. All tokens are CSS variables in `src/index.css`, defined for both themes, and every text/background pair is at least 4.5:1 (WCAG AA).
- **Type.** Geist Variable for the interface and Geist Mono Variable for identifiers, payloads and offsets (both OFL-1.1). Self-hosted through the `@fontsource-variable/geist` and `@fontsource-variable/geist-mono` packages, so they are plain woff2 files that satisfy the CSP (no `data:` URLs) and need no network at runtime. Inter, the default typeface of generated sites, was dropped. Numbers use tabular figures (`.num`). Table heads and labels are sentence case, not tracked capitals.
- **Shape.** Radii of 4, 6 and 8 px, flat surfaces with borders instead of shadows (shadow only on floating menus and dialogs), a `.card` utility and a visible focus ring on every control. No decorative grids or gradients.
- **State.** Status badges always carry a dot and a word, so state never depends on colour alone. Loading uses skeletons; empty and error states have an icon and a sentence.
- **Motion.** One short entrance on page content and the skeleton shimmer; both are off under `prefers-reduced-motion`.
- **Charts.** `src/components/Sparkline.tsx` draws the live lag and throughput sparklines with visx (MIT): React components that render plain SVG from numbers. visx was chosen because it injects no `<style>` element at runtime (verified in the package sources), which `style-src 'self'` would block; charting libraries that inject styles or need `unsafe-inline` were rejected. Sparklines are labelled `role="img"` and the numbers stay in the table. `src/components/Bars.tsx` holds plain-element percentage bars and stat strips; no library is needed for those.
- **Icons.** `src/components/icons.tsx` re-exports a fixed set from lucide-react (ISC), tree-shaken, decorative and `aria-hidden`. The StreamCore logo mark stays our own inline SVG.

## Screens

| Route | Screen |
|---|---|
| `/login` | Email and password. `next` (same-origin path only) says where to go afterwards. 401 "Wrong email or password", 429 "Too many attempts, try again in N s" (from `Retry-After`) |
| `/register` | Display name, email, password (12 to 128 characters, server field errors shown inline). `?invite=<token>` sends the token with the request. While registration is closed (`registrationOpen` from `GET /auth/setup`) and there is no invite, the page shows "Registration is closed; ask for an invite" instead of the form, and `/login` offers no account creation |
| `/invite/:token` | Workspace name, role and expiry from `GET /invites/{token}`. Signed in: Join (accept). Signed out: links to register (token carried) and login (`next` back to the invite) |
| `/account` | Edit display name and email (a new email asks for the password; disabled for single sign-on accounts), change password, sign out. Single sign-on says when no provider is configured. A workspace that refuses this session shows one line in Access tokens, not an error block |
| `/` | Redirects to the last used workspace, else the first membership; with none, a "Create your first workspace" form |
| `/w/:ws` | Clusters: list with a Sandbox badge, security protocol and credential summary, Register, Edit (PATCH), Test connection (an unreachable cluster is explained, with a hint for `localhost`, and the technical detail collapsed), delete with confirmation, Load more. `/w/:ws/clusters` redirects here |
| `/w/:ws/clusters/:clusterId` | Redirects to Topics; header (with a Sandbox badge when the cluster is one) with tabs Topics, Consumer groups, Live, DLQs, Diagnostics |
| `/w/:ws/clusters/:clusterId/topics` and `/topics/:topic` | Topics (debounced search, show-internal toggle, Create topic for operators on a sandbox and admins elsewhere, with the name typed again on production); partitions, non-default configs, DLQ badge and admin DLQ controls, on a DLQ the latest failed events of all partitions with their failure reason, Browse events (with an Error column for DLQ events, Replay for operators and above) |
| `/w/:ws/clusters/:clusterId/groups` and `/groups/:groupId` | Consumer groups; members with assignments and partition lag |
| `/w/:ws/clusters/:clusterId/live` | Server-sent events: per-group lag and per-topic records/s with sparklines |
| `/w/:ws/clusters/:clusterId/dlqs` | Topics treated as dead letter queues, with the source (`marked` by an admin or `convention` by name) |
| `/w/:ws/clusters/:clusterId/diagnostics` | Diagnostic reports (ADR-0023), newest first: start time, status, findings by severity, who started it. Run diagnosis (operator and above; disabled with an explanation for viewers; a 409 shows the server's message). Polls every 1.5 s while a report is running |
| `/w/:ws/clusters/:clusterId/diagnostics/:reportId` | One report: sample window, counts and a note when the snapshot was capped; findings grouped by severity with explanation, evidence (linked to topics and groups) and next checks; "No rule matched" when empty; the stored error when failed; whether a model was used |
| `/w/:ws/replays` and `/replays/:replayId` | Replay jobs (status filter, source to target, records done of planned, requested by, approved by, created); a job shows its plan, progress, error, expiry and the actions Approve, Reject and Cancel |
| `/w/:ws/offset-resets` and `/offset-resets/:offsetResetId` | Consumer group offset resets (status filter); a request shows its per-partition plan (committed, new, skipped, read again), "Proposed by the model" when it is, and approve, reject and withdraw by role. Started with **Reset offsets** on a consumer group, which shows the plan before you leave the dialog |
| `/w/:ws/lab`, `/lab/runs` and `/lab/runs/:runId` | Reliability lab: experiment catalogue with a Run dialog; runs table; a run with its report |
| `/w/:ws/members` | Name, email, role, joined. Admins change roles (the owner option only for owners) and remove members with confirmation; a last-owner 409 is explained. |
| `/w/:ws/settings` | In the navigation for every member. Workspace name (owners), [workspace guardrails](../control-plane/README.md#workspace-guardrails-adr-0026) (editable by owners, with the one-admin warning; hidden content elsewhere reads "Payload hidden for your role"), and for admins [webhooks](../webhooks.md) (which say when the webhook allowlist is empty) and [SCIM](../auth/scim.md). Owners have a danger zone that deletes the workspace after its name is typed. `/w/:ws/guardrails`, `/webhooks`, `/scim` and `/sso` redirect here |
| `/w/:ws/invites` | Open invites (role, note, created by, expires), create, revoke |
| `/w/:ws/api-keys` | Keys (name, prefix, role, created by, created, expires, last used, revoked badge), create, revoke with confirmation |
| `/w/:ws/audit` | Newest-first events: time, actor, action, the target's name (`deleted` or `no longer a member` when gone) and a one-line summary with the raw JSON behind Details. The action filter matches prefixes (`replay` finds `replay.*`, ADR-0035). Load older events, Verify chain (ok, number checked, first broken id) |
| `/clusters/...` | Phase 3 URLs: redirect to `/w/local/clusters/...` |
| anything else | Not found |

The header holds the workspace switcher (memberships from `GET /me`, Create workspace with the slug pattern `^[a-z0-9][a-z0-9-]{2,39}$`), the caller's role badge, the workspace navigation and the user menu. The role decides which navigation items and buttons are shown: Members is visible to every member; Invites, API keys and Audit to admin and above; Register, Edit and Delete cluster to admin and above. This is a convenience only. The server is the authority, and every 403 is rendered as a clear message. A refusal for the way you signed in (`mfa-required`, `sso-required`) shows only that message, with a link to the Account page or the provider's sign-in button.

At 390 px no page is wider than the screen: the header drops the wordmark and display name and is not sticky, and the navigation and cluster tabs wrap. Lists with actions (and the audit log) turn into one card per row when their box is narrower than 960 px; other tables scroll inside their box, with a shadow on the edge that has more. Destructive actions are confirmed on the page that follows them, and guardrail checkboxes show "Saving…" then "Saved", going back with an error if the server refuses.

An unreachable cluster answers after the control plane's Kafka timeout (8 s) and the console does not retry it. A form shows a server field error it has no input for as a form error.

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

## Sandbox, DLQs, replay and the lab

**Sandbox clusters.** A cluster with `isSandbox` shows a Sandbox badge in the list and in the cluster header. Admins get a "Sandbox cluster" checkbox when registering or editing (sent as `isSandbox`; on edit only when it changed) with the text "Replays and lab experiments target sandbox clusters by default. Mark only clusters whose consumers have no real side effects."

**DLQs.** The DLQs tab calls `GET .../dlqs`. A DLQ's topic page reads the newest 20 events of each partition with records (at most 24 partitions, one browse request each) and lists the newest 20 with their failure reason. The topic page reads the DLQ state from `TopicDetail.dlq` (contract 0.5.1), shows a DLQ badge and gives admins three buttons that `PUT .../settings`: Mark as DLQ (`{"dlq": true}`), Mark as not a DLQ (`false`) and Use naming convention (`null`). In the event browser an event with `dlq` gets an `error` badge and exception class in an Error column. The details panel shows the decoded message, class and original topic, partition and offset as plain text. Operators and above get Replay to original topic, which opens the replay form with the source set to this event on the DLQ topic and the target set to the original topic on the same cluster.

**Replay flow.** Browse events, then Replay this page, Replay this event, or Replay to original topic (operator and above). The form asks for the source range (topic, partition, from, to inclusive, optional filter), the target (every workspace cluster, sandboxes first, each labelled Sandbox or Production, and a topic, suggested from the target cluster as you type, with Create topic… to make a new one and select it) and the options with the contract limits: 1 to 10,000 records per second and 1 to 1,000,000 records. Creating the plan is a dry run and writes nothing; the console then opens the job page, which shows the plan: records, size, first and last offset, redacted sample records rendered like the event browser (text and badges only), and a PRODUCTION warning block when `plan.production` is true.

**Safety UX.**
- *Idempotency key.* Each opening of the replay form draws a new `Idempotency-Key` with `crypto.randomUUID` (with a `getRandomValues` fallback for plain-HTTP hosts). A retry of the same submit sends the same key, so a repeated request never plans twice. Closing and reopening the form gives a new key.
- *Sandbox approval* is a simple confirm dialog.
- *Production approval* needs an admin and the exact target topic typed into a field (case-sensitive). The button stays disabled until the text matches, and the typed value is sent as `confirmTopic`. Operators see the button disabled with an explanation. The server stays authoritative: a 403 or 409 is shown as returned.
- *At-least-once note.* The job page always says that records after the last checkpoint may be written twice if the control plane restarts, and that each replayed record carries the headers `streamcore-replay-id` and `streamcore-source`.
- A planned job shows when it expires (24 hours after creation). While a job is approved or running, the page polls every 2 s and stops at a terminal status. Reject (planned) and Cancel (approved or running) ask for confirmation.

**Model proposals.** A report with a proposal shows it under the model section, labelled unverified, with Plan this replay (opens the job page) and Dismiss for operators and above. The job page of such a replay says "Proposed by the model (unverified)" and links the report. The Guardrails section has the toggle, for owners.

**Lab.** The catalogue (`GET /lab/experiments`) shows each experiment's description, invariants and the seeded bugs it catches. Run opens a dialog with the sandbox clusters only (with instructions for marking one when there is none), number fields generated from the experiment's `defaults` with `max` from its `limits`, and a checkbox per seeded bug with the experiment's `catches` preselected ("Turn bugs off to see a passing run"). A run page polls every 2 s while running and then shows the invariants table (pass or fail, evidence as pretty JSON text), baseline against fault measurements, configuration, environment, the limit that stopped the run (if any) and the cleanup status. A finished run says what the result means: a failure with seeded bugs on is the expected one. Cancel is offered to operators while a run is active.

Replays and Lab are in the main navigation for every member. Action buttons (Replay, Approve, Reject, Cancel, Run) are hidden below operator; Approve for production is only enabled for admins. This is a convenience; the server decides.

Tests: `src/test/sandbox-dlq.test.tsx`, `replay.test.tsx` and `lab.test.tsx` cover the request bodies, the idempotency key, the typed confirmation, polling, role visibility and hostile strings (DLQ exception messages, replay samples, lab evidence) rendered as text.
