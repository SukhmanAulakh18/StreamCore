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

/** Full-page navigation to the server (single sign-on); an object so tests can replace it. */
export const browser = {
  assign(path: string): void {
    window.location.assign(path);
  },
};

/** Where the browser starts a single sign-on. */
export const ssoStartPath = (providerId: string) => `/oauth2/authorization/${encodeURIComponent(providerId)}`;

/** The fixed codes the server puts in `?sso=`; anything else gets the general message. */
export function ssoMessage(code: string): string {
  switch (code) {
    case "email_unverified":
      return "Your identity provider has not verified your email address.";
    case "domain_not_allowed":
      return "Your email domain is not allowed for this identity provider.";
    case "account_exists":
      return "An account with this email already exists. Sign in with your password, then link the provider on the Account page.";
    case "identity_in_use":
      return "That identity is already linked to another account.";
    case "not_ready":
      return "This installation has no account yet. Create the first account with a password.";
    case "unavailable":
      return "The identity provider cannot be reached. Try again later.";
    case "rate_limited":
      return "Too many failed attempts. Try again later.";
    default:
      return "Single sign-on failed. Try again.";
  }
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
