import { expect, type Page } from "@playwright/test";

export const BASE = process.env.STREAMCORE_URL ?? "http://127.0.0.1:8080";
export const WS = "local";
export const API = `/api/v1/workspaces/${WS}`;
export const EMAIL = process.env.E2E_EMAIL ?? "owner@example.com";
export const PASSWORD = process.env.E2E_PASSWORD ?? "gate-test-correct-horse-9";

/**
 * Signs in as the gate account, or registers it when it does not exist yet (the first account owns workspace `local`;
 * once any account exists registration is closed, so a re-run against a running stack must take the sign-in path).
 */
export async function signInAsOwner(page: Page) {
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
