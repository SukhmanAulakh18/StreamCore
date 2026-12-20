import { expect, test, type Browser, type BrowserContext, type Page } from "@playwright/test";

// Gate: against a freshly started `docker compose up` (or one that is already running), the first account owns
// workspace `local`; the console shows the bundled demo cluster's topics, redacted events and consumer-group lag
// with no script injection and no CSP violations, and the Phase 4 access controls (API keys, invites and roles,
// audit log, CSRF, session cookie flags, logout) work end to end.

const BASE = process.env.STREAMCORE_URL ?? "http://127.0.0.1:8080";
const WS = "local";
const API = `/api/v1/workspaces/${WS}`;
const EMAIL = process.env.E2E_EMAIL ?? "owner@example.com";
const PASSWORD = process.env.E2E_PASSWORD ?? "gate-test-correct-horse-9";
const CARD_NUMBER = "4111111111111111";
const XSS_MARKUP = "<img src=x onerror=alert(1)>";

/**
 * Signs in as the gate account, or registers it when it does not exist yet (the first account owns workspace `local`;
 * once any account exists registration is closed, so a re-run against a running stack must take the sign-in path).
 */
async function signInAsOwner(page: Page) {
  const workspaceNav = page.getByRole("navigation", { name: "Workspace" });
  await page.goto("/login");
  await page.getByLabel("Email").fill(EMAIL);
  await page.getByLabel("Password").fill(PASSWORD);
  await page.getByRole("button", { name: "Sign in" }).click();
  const wrong = page.getByText("Wrong email or password.");
  await expect(wrong.or(workspaceNav)).toBeVisible();
  if (await wrong.isVisible()) {
    await page.goto("/register");
    await page.getByLabel("Display name").fill("Gate Owner");
    await page.getByLabel("Email").fill(EMAIL);
    await page.getByLabel("Password").fill(PASSWORD);
    await page.getByRole("button", { name: "Create account" }).click();
    await expect(workspaceNav).toBeVisible();
  }
}

/** Reads the XSRF-TOKEN cookie in the page and sends a POST with the X-XSRF-TOKEN header; returns the status. */
async function postWithXsrf(page: Page, path: string, body: unknown): Promise<number> {
  return page.evaluate(
    async ([p, b]) => {
      const token = decodeURIComponent(document.cookie.split("; ").find((c) => c.startsWith("XSRF-TOKEN="))?.slice("XSRF-TOKEN=".length) ?? "");
      const r = await fetch(p as string, {
        method: "POST",
        headers: { "content-type": "application/json", "x-xsrf-token": token },
        body: JSON.stringify(b),
      });
      return r.status;
    },
    [path, body] as const,
  );
}

async function browse(page: Page, partition: number, filter: string) {
  const region = page.getByRole("region", { name: "Browse events" });
  await region.getByLabel("Partition").selectOption(String(partition));
  await region.getByLabel("Filter (key or value contains)").fill(filter);
  const response = page.waitForResponse((r) => /\/topics\/[^/]+\/events/.test(r.url()) && r.request().method() === "GET");
  await region.getByRole("button", { name: "Browse" }).click();
  expect((await response).status()).toBe(200);
  return region;
}

test("phase 3: topics, redacted events, XSS-safe rendering, lag and live view", async ({ page }) => {
  const cspViolations: string[] = [];
  const dialogs: string[] = [];
  page.on("console", (m) => {
    if (/content security policy|refused to (load|execute|apply|connect)/i.test(m.text())) cspViolations.push(m.text());
  });
  page.on("pageerror", (e) => cspViolations.push(`pageerror: ${e.message}`));
  page.on("dialog", async (d) => {
    dialogs.push(d.message());
    await d.dismiss();
  });

  await signInAsOwner(page);

  // The document is served with a CSP that forbids inline script.
  const main = await page.goto(`/w/${WS}`);
  expect(main?.headers()["content-security-policy"]).toContain("script-src 'self'");

  // 1. The bundled cluster is registered (poll for up to 3 minutes).
  const clusterLink = page.getByRole("link", { name: "local-compose" });
  await expect(async () => {
    await page.reload();
    await expect(clusterLink).toBeVisible({ timeout: 5_000 });
  }).toPass({ timeout: 180_000, intervals: [2_000] });
  await clusterLink.click();

  // 2. Topics with non-zero message counts.
  const topicRow = (name: string) => page.getByRole("row").filter({ has: page.getByRole("link", { name, exact: true }) });
  await expect(async () => {
    await page.reload();
    for (const name of ["orders", "payments", "customer-events"]) {
      const messages = (await topicRow(name).getByRole("cell").nth(3).innerText({ timeout: 5_000 })).replace(/\D/g, "");
      expect(Number(messages)).toBeGreaterThan(0);
    }
  }).toPass({ timeout: 180_000, intervals: [3_000] });
  const topicsUrl = page.url();

  // 3. Orders: events are browsable.
  await page.getByRole("link", { name: "orders", exact: true }).click();
  let region = await browse(page, 0, "");
  // Wait for a data row. `not.toHaveCount(1)` is satisfied by 0 rows (the table is not rendered until the response has
  // been processed), which made this step race the render and fail on slow runners (CI run 50660970096).
  await expect(region.getByRole("row").nth(1)).toBeVisible(); // more than the header row

  // 4. Payments: sensitive fields are redacted, and the card number never reaches the page.
  await page.goto(topicsUrl);
  await page.getByRole("link", { name: "payments", exact: true }).click();
  region = await browse(page, 0, "");
  await expect(region.getByText("redacted", { exact: true }).first()).toBeVisible();
  await expect(region.getByText("[REDACTED]").first()).toBeVisible();
  expect(await page.content()).not.toContain(CARD_NUMBER);
  expect(await page.locator("body").innerText()).not.toContain(CARD_NUMBER);

  // 5. Customer events: the XSS record renders as text, never as markup, and runs nothing.
  await page.goto(topicsUrl);
  await page.getByRole("link", { name: "customer-events", exact: true }).click();
  let found = false;
  for (const partition of [0, 1, 2]) {
    region = await browse(page, partition, "onerror");
    const hit = region.getByText(XSS_MARKUP, { exact: false }).first();
    if (await hit.isVisible({ timeout: 3_000 }).catch(() => false)) {
      found = true;
      await expect(hit).toContainText(XSS_MARKUP);
      expect(await region.locator('img[src="x"]').count()).toBe(0);
      break;
    }
  }
  expect(found, "the XSS record is listed in one of the three partitions").toBe(true);
  expect(await page.locator('img[src="x"]').count()).toBe(0);

  // 6. Consumer groups: the slow `fulfillment` group has lag.
  await page.goto(topicsUrl);
  await page.getByRole("link", { name: "Consumer groups" }).click();
  const groupRow = page.getByRole("row").filter({ has: page.getByRole("link", { name: "fulfillment", exact: true }) });
  await expect(async () => {
    await page.reload();
    const lag = (await groupRow.getByRole("cell").nth(3).innerText({ timeout: 5_000 })).replace(/\D/g, "");
    expect(Number(lag)).toBeGreaterThan(0);
  }).toPass({ timeout: 120_000, intervals: [3_000] });

  // 7. Live view: at least two samples, so a records/s rate appears for orders.
  await page.getByRole("link", { name: "Live" }).click();
  const ordersRate = page.getByRole("row").filter({ has: page.getByText("orders", { exact: true }) }).getByRole("cell").nth(1);
  await expect(ordersRate).toHaveText(/^\d/, { timeout: 60_000 });
  await expect(page.getByRole("row").filter({ has: page.getByText("fulfillment", { exact: true }) })).toBeVisible();

  expect(dialogs, "no JavaScript dialog opened").toEqual([]);
  expect(cspViolations, "no CSP violations or page errors").toEqual([]);
});

test("phase 4: API keys, invites and roles, audit chain, CSRF, cookie flags, logout", async ({ page, context, browser }) => {
  await signInAsOwner(page);
  await page.goto(`/w/${WS}/api-keys`);
  const keyName = `gate-${Date.now()}`;

  // (f) Session cookie flags, and the CSP header is still present.
  const session = (await context.cookies()).find((c) => c.name === "SC_SESSION");
  expect(session, "SC_SESSION cookie").toBeDefined();
  expect(session?.httpOnly).toBe(true);
  expect(session?.sameSite).toBe("Lax");
  const doc = await page.goto(`/w/${WS}/api-keys`);
  expect(doc?.headers()["content-security-policy"]).toContain("script-src 'self'");

  // (a) Create an API key, use it as a bearer token, revoke it, see it rejected.
  await page.getByRole("button", { name: "Create API key" }).first().click();
  await page.getByLabel("Name").fill(keyName);
  await page.getByRole("button", { name: "Create key" }).click();
  const key = await page.getByLabel("API key", { exact: true }).inputValue();
  expect(key.length).toBeGreaterThan(20);
  await page.getByRole("button", { name: "Done" }).click();
  const bearer = { headers: { Authorization: `Bearer ${key}` } };
  const ok = await anonymous(browser, `${API}/clusters`, bearer);
  expect(ok).toBe(200);
  await page.getByRole("button", { name: `Revoke ${keyName}` }).click();
  await page.getByRole("dialog").getByRole("button", { name: "Revoke" }).click();
  await expect(page.getByRole("row").filter({ hasText: keyName }).getByText("revoked")).toBeVisible();
  expect(await anonymous(browser, `${API}/clusters`, bearer)).toBe(401);

  // (d) A cookie-authenticated mutation without the XSRF header is refused.
  const noXsrf = await page.request.post(`${API}/clusters`, { data: { name: "csrf-probe", bootstrapServers: "kafka:9092" } });
  expect(noXsrf.status()).toBe(403);

  // (b) Invite a viewer, register through the invite in a separate browser context.
  await page.goto(`/w/${WS}/invites`);
  await page.getByRole("button", { name: "Create invite" }).first().click();
  await page.getByRole("button", { name: "Create invite" }).last().click();
  const inviteUrl = await page.getByLabel("Invite link").inputValue();
  expect(inviteUrl).toContain("/invite/");
  await page.getByRole("button", { name: "Done" }).click();

  const viewerCtx: BrowserContext = await browser.newContext({ baseURL: BASE });
  try {
    const viewer = await viewerCtx.newPage();
    await viewer.goto(inviteUrl);
    await viewer.getByRole("link", { name: "Create an account to join" }).click();
    await viewer.getByLabel("Display name").fill("Gate Viewer");
    await viewer.getByLabel("Email").fill(`viewer-${Date.now()}@example.com`);
    await viewer.getByLabel("Password").fill("viewer-correct-horse-staple-7");
    await viewer.getByRole("button", { name: "Create account" }).click();
    const nav = viewer.getByRole("navigation", { name: "Workspace" });
    await expect(nav).toBeVisible();
    await expect(viewer).toHaveURL(new RegExp(`/w/${WS}$`));
    await expect(nav.getByRole("link", { name: "Clusters" })).toBeVisible();
    for (const hidden of ["API keys", "Invites", "Audit"]) await expect(nav.getByRole("link", { name: hidden })).toHaveCount(0);
    await expect(viewer.getByRole("link", { name: "local-compose" })).toBeVisible();
    expect(await postWithXsrf(viewer, `${API}/clusters`, { name: "viewer-probe", bootstrapServers: "kafka:9092" })).toBe(403);
  } finally {
    await viewerCtx.close();
  }

  // (c) The audit log lists the key events and the hash chain verifies.
  await page.goto(`/w/${WS}/audit`);
  await expect(page.getByRole("cell", { name: "api_key.created", exact: true }).first()).toBeVisible();
  await expect(page.getByRole("cell", { name: "api_key.revoked", exact: true }).first()).toBeVisible();
  await page.getByRole("button", { name: "Verify chain" }).click();
  await expect(page.getByText(/Chain intact/)).toBeVisible();

  // (e) Logout: the workspace is no longer reachable.
  await page.getByRole("button", { name: "Account menu" }).click();
  await page.getByRole("menuitem", { name: "Sign out" }).click();
  await expect(page).toHaveURL(/\/login/);
  await page.goto(`/w/${WS}`);
  await expect(page).toHaveURL(/\/login/);
});

/** A request with no cookies at all (a fresh context), so only the Authorization header can authenticate it. */
async function anonymous(browser: Browser, path: string, opts: { headers: Record<string, string> }): Promise<number> {
  const ctx = await browser.newContext({ baseURL: BASE });
  try {
    return (await ctx.request.get(path, opts)).status();
  } finally {
    await ctx.close();
  }
}
