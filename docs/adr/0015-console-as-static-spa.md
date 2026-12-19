# ADR-0015: The console is a static React app served by the control plane

## Status
Accepted (2026-12-19). Implemented in Phase 3. Replaces the Next.js choice in `docs/architecture/technology.md`.

## Context
The console shows data from the control plane's REST API. It needs no server-side rendering, no search engine indexing and no backend of its own. The threat model requires event payloads to be rendered as text only, under a strict Content Security Policy (T-6).

## Options considered
1. Next.js with its own Node server, proxying `/api` to the control plane
2. Next.js static export, served by the control plane
3. Vite + React + TypeScript single-page app, built to static files and served by the control plane

## Decision
Option 3. The console is built with Vite, React, TypeScript, Tailwind CSS and shadcn/ui (Radix primitives), with React Router for routes and TanStack Query for data fetching. The build output is copied into the control plane's static resources, so one process on one origin serves both the console and `/api`. During development, Vite's dev server proxies `/api` to the control plane.

## Reasons
- **Strict CSP.** A Vite build loads only external script files, so the control plane can send `script-src 'self'` with no `'unsafe-inline'`. Next.js output includes inline bootstrap scripts on every page, which would need nonces from a server or a weaker policy.
- **One origin.** No CORS configuration, and Phase 4's cookie sessions and CSRF tokens stay simple.
- **One container.** Docker Compose runs Kafka, PostgreSQL and a single app container.
- Server rendering brings nothing to a local, authenticated tool.

## Trade-offs
- No server-side rendering or per-route code from a framework; routes are client-side.
- The control plane must route unknown non-API paths to `index.html`.
- Two build tools (Gradle and npm); the Gradle build runs the npm build for the packaged app.

## Validation
A Playwright test that a stored script payload renders as text and never runs, and a response header test for the CSP.

## Revisit when
A public, indexable surface (for example a hosted marketing site or docs site) is needed; that would be a separate app.
