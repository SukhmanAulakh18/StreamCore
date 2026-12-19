// Session plumbing shared by the API client and the UI: CSRF cookie, 401 notification, safe `next`.

/** Read a cookie at call time (never cached): the server may rotate XSRF-TOKEN on login. */
export function readCookie(name: string): string | undefined {
  for (const part of document.cookie.split(";")) {
    const i = part.indexOf("=");
    if (i < 0) continue;
    if (part.slice(0, i).trim() !== name) continue;
    const raw = part.slice(i + 1).trim();
    try {
      return decodeURIComponent(raw);
    } catch {
      return raw;
    }
  }
  return undefined;
}

type Listener = () => void;
let unauthorized: Listener | null = null;

/** The auth bridge registers here; the API client calls notifyUnauthorized on a 401. */
export function setUnauthorizedListener(fn: Listener | null): void {
  unauthorized = fn;
}
export function notifyUnauthorized(): void {
  unauthorized?.();
}

/**
 * Accept only same-origin relative paths for post-login redirects. Rejects absolute URLs,
 * protocol-relative `//host`, backslash tricks, `javascript:` and control characters.
 */
export function safeNext(next: string | null | undefined): string | null {
  if (!next || next.length > 2048) return null;
  if (!next.startsWith("/") || next.startsWith("//")) return null;
  if (/[\\\u0000-\u001f\u007f]/.test(next)) return null;
  try {
    const u = new URL(next, "http://sc.invalid");
    if (u.origin !== "http://sc.invalid") return null;
  } catch {
    return null;
  }
  return next;
}

export function loginPath(current: string): string {
  const next = safeNext(current);
  return next && !/^\/(login|register)(\/|\?|$)/.test(next) ? `/login?next=${encodeURIComponent(next)}` : "/login";
}

const WS_KEY = "streamcore.lastWorkspace";
const SLUG = /^[a-z0-9][a-z0-9-]{0,62}$/;

/** The only thing the console keeps in localStorage: the slug of the last workspace used. */
export function getLastWorkspace(): string | null {
  try {
    const v = localStorage.getItem(WS_KEY);
    return v && SLUG.test(v) ? v : null;
  } catch {
    return null;
  }
}
export function setLastWorkspace(slug: string): void {
  try {
    if (SLUG.test(slug)) localStorage.setItem(WS_KEY, slug);
  } catch {
    /* storage unavailable: nothing to remember */
  }
}
export function clearLastWorkspace(): void {
  try {
    localStorage.removeItem(WS_KEY);
  } catch {
    /* ignore */
  }
}
