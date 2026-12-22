import { expect, test, type Page } from "@playwright/test";
import { BASE, signInAsOwner, WS } from "./helpers";

// Phase 8 console: an operator (here the owner) runs a diagnosis on the bundled cluster and reads the report; a viewer
// cannot start one. Which rules fire depends on how long the demo stack has been running, so only the structure of the
// report is asserted. Named to run after gate.spec.ts, which needs a fresh stack to register the first account.

async function openDiagnostics(page: Page) {
  const clusterLink = page.getByRole("link", { name: "local-compose" });
  await expect(async () => {
    await page.goto(`/w/${WS}`);
    await expect(clusterLink).toBeVisible({ timeout: 5_000 });
  }).toPass({ timeout: 180_000, intervals: [2_000] });
  await clusterLink.click();
  await page.getByRole("navigation", { name: "Cluster sections" }).getByRole("link", { name: "Diagnostics" }).click();
  await expect(page.getByRole("heading", { name: "Diagnostics" })).toBeVisible();
}

test("phase 8: run a diagnosis, open the report, and a viewer cannot run one", async ({ page, browser }) => {
  const problems: string[] = [];
  page.on("console", (m) => {
    if (/content security policy|refused to (load|execute|apply|connect)/i.test(m.text())) problems.push(m.text());
  });
  page.on("pageerror", (e) => problems.push(`pageerror: ${e.message}`));

  await signInAsOwner(page);
  await openDiagnostics(page);

  await page.getByRole("button", { name: "Run diagnosis" }).click();
  const newest = page.getByRole("table", { name: "Diagnostic reports" }).getByRole("row").nth(1);
  await expect(newest.getByText("DONE", { exact: true })).toBeVisible({ timeout: 90_000 });
  await newest.getByRole("link", { name: /^Open report/ }).click();

  await expect(page.getByRole("heading", { name: "Diagnosis report" })).toBeVisible();
  await expect(page.getByRole("heading", { name: /^Findings/ })).toBeVisible();
  const noMatch = page.getByText("No rule matched", { exact: true });
  const finding = page.getByRole("region", { name: /^(Critical|Warning|Info) findings$/ }).first();
  await expect(noMatch.or(finding)).toBeVisible();
  if (await finding.isVisible()) {
    await expect(finding.getByRole("table", { name: /^Evidence for / }).first()).toBeVisible();
  }
  await expect(page.getByText("No model used: no model configured")).toBeVisible();

  // A viewer joins through an invite and sees the button, disabled.
  await page.goto(`/w/${WS}/invites`);
  await page.getByRole("button", { name: "Create invite" }).first().click();
  await page.getByRole("button", { name: "Create invite" }).last().click();
  const inviteUrl = await page.getByLabel("Invite link").inputValue();
  const viewerCtx = await browser.newContext({ baseURL: BASE });
  try {
    const viewer = await viewerCtx.newPage();
    await viewer.goto(inviteUrl);
    await viewer.getByRole("link", { name: "Create an account to join" }).click();
    await viewer.getByLabel("Display name").fill("Diagnostics Viewer");
    await viewer.getByLabel("Email").fill(`diag-viewer-${Date.now()}@example.com`);
    await viewer.getByLabel("Password").fill("viewer-correct-horse-staple-7");
    await viewer.getByRole("button", { name: "Create account" }).click();
    await expect(viewer.getByRole("navigation", { name: "Workspace" })).toBeVisible();
    await openDiagnostics(viewer);
    await expect(viewer.getByRole("button", { name: "Run diagnosis" })).toBeDisabled();
    await expect(viewer.getByText("needs the operator role or above")).toBeVisible();
    await expect(viewer.getByRole("table", { name: "Diagnostic reports" })).toBeVisible();
  } finally {
    await viewerCtx.close();
  }

  expect(problems, "no CSP violations or page errors").toEqual([]);
});
