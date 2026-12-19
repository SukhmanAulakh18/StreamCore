import { expect, test, type Page } from "@playwright/test";

// Phase 3 gate: against a freshly started `docker compose up`, the console shows the bundled demo cluster's
// topics, redacted events and consumer-group lag, with no script injection and no CSP violations.

const CARD_NUMBER = "4111111111111111";
const XSS_MARKUP = "<img src=x onerror=alert(1)>";

async function browse(page: Page, partition: number, filter: string) {
  const region = page.getByRole("region", { name: "Browse events" });
  await region.getByLabel("Partition").selectOption(String(partition));
  await region.getByLabel("Filter (key or value contains)").fill(filter);
  const response = page.waitForResponse((r) => /\/topics\/[^/]+\/events/.test(r.url()) && r.request().method() === "GET");
  await region.getByRole("button", { name: "Browse" }).click();
  expect((await response).status()).toBe(200);
  return region;
}

test("phase 3 gate: topics, redacted events, XSS-safe rendering, lag and live view", async ({ page }) => {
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

  // The document is served with a CSP that forbids inline script.
  const main = await page.goto("/");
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
  await expect(region.getByRole("row")).not.toHaveCount(1); // more than the header row
  expect(await region.getByRole("row").count()).toBeGreaterThan(1);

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
