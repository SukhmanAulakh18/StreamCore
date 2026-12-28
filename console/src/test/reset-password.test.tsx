import { screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { calls, json, mockApi, problem, renderApp } from "./helpers";

afterEach(() => {
  vi.unstubAllGlobals();
});

const signedOut = {
  "GET /api/v1/me": problem(401, "Unauthorized"),
  "GET /api/v1/auth/providers": json({ items: [] }),
};

describe("password reset", () => {
  it("is linked from the sign-in page and explains whom to ask", async () => {
    mockApi(signedOut);
    renderApp("/login");
    await userEvent.click(await screen.findByRole("link", { name: "Forgot your password?" }));
    expect(await screen.findByText(/Ask the person who runs this installation/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "How the operator creates a reset link" })).toHaveAttribute("href", expect.stringContaining("docs/auth/mfa.md#password-reset"));
    expect(screen.queryByLabelText("New password")).not.toBeInTheDocument();
  });

  it("sends the token from the link with the new password", async () => {
    const f = mockApi({ ...signedOut, "POST /api/v1/auth/password-reset": () => new Response(null, { status: 204 }) });
    renderApp("/reset-password#token=abc123");
    await userEvent.type(await screen.findByLabelText("New password"), "a-much-better-passphrase-7");
    await userEvent.click(screen.getByRole("button", { name: "Set password" }));
    expect(await screen.findByRole("status")).toHaveTextContent("Sign in with your new password");
    expect(JSON.parse(String(calls(f, "POST")[0]!.init.body))).toEqual({ token: "abc123", newPassword: "a-much-better-passphrase-7" });
  });

  it("says when the link no longer works", async () => {
    mockApi({ ...signedOut, "POST /api/v1/auth/password-reset": problem(400, "Validation failed", { errors: [{ field: "token", message: "This reset link is not valid." }] }) });
    renderApp("/reset-password#token=used");
    await userEvent.type(await screen.findByLabelText("New password"), "a-much-better-passphrase-7");
    await userEvent.click(screen.getByRole("button", { name: "Set password" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("This reset link is not valid. Ask the operator for a new one.");
  });
});
