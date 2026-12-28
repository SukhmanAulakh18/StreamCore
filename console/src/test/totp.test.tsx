import { QrCode } from "@/components/QrCode";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { calls, json, me, mockApi, problem, renderApp } from "./helpers";

beforeEach(() => {
  localStorage.clear();
});
afterEach(() => {
  vi.unstubAllGlobals();
});

const none = json({ items: [] });
const loc = () => screen.getByTestId("location").textContent;
const body = (init: RequestInit) => JSON.parse(String(init.body)) as unknown;

async function password() {
  await userEvent.type(await screen.findByLabelText("Email"), "ada@example.com");
  await userEvent.type(screen.getByLabelText("Password"), "correct-horse-battery");
  await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
}

/** The path the QR component must draw for a text, so the test fails if it encodes anything else. */
function modules(text: string): string {
  const { container, unmount } = render(<QrCode text={text} label="expected" />);
  const d = container.querySelector("path")!.getAttribute("d")!;
  unmount();
  return d;
}

describe("second step of sign-in", () => {
  const login = (second: Response) =>
    mockApi({
      "GET /api/v1/auth/providers": none,
      "POST /api/v1/auth/login": json({ secondFactorRequired: true }, 202),
      "POST /api/v1/auth/login/totp": second,
      "GET /api/v1/me": json(me()),
    });

  it("asks for a code and signs in with it", async () => {
    const f = login(json(me()));
    renderApp("/login?next=%2Faccount");
    await password();
    await userEvent.type(await screen.findByLabelText("Code"), "123456");
    expect(loc()).toContain("/login");
    await userEvent.click(screen.getByRole("button", { name: "Verify" }));
    await waitFor(() => expect(loc()).toBe("/account"));
    expect(body(calls(f, "POST")[1]!.init)).toEqual({ code: "123456" });
  });

  it("takes a recovery code instead", async () => {
    const f = login(problem(401, "Unauthorized", { type: "https://streamcore.dev/problems/invalid-code" }));
    renderApp("/login");
    await password();
    await userEvent.click(await screen.findByRole("button", { name: "Use a recovery code" }));
    await userEvent.type(screen.getByLabelText("Recovery code"), "AAAA-BBBB-CCCC-DDDD");
    await userEvent.click(screen.getByRole("button", { name: "Verify" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("not correct");
    expect(body(calls(f, "POST")[1]!.init)).toEqual({ recoveryCode: "AAAA-BBBB-CCCC-DDDD" });
  });

  it("goes back to the password when the pending sign-in expired", async () => {
    login(problem(401, "Unauthorized", { type: "https://streamcore.dev/problems/login-expired" }));
    renderApp("/login");
    await password();
    await userEvent.type(await screen.findByLabelText("Code"), "123456");
    await userEvent.click(screen.getByRole("button", { name: "Verify" }));
    expect(await screen.findByLabelText("Password")).toHaveValue("");
    expect(screen.getByRole("alert")).toHaveTextContent("expired");
  });
});

describe("account second factor", () => {
  const api = (enabled: boolean, extra: Parameters<typeof mockApi>[0] = {}) =>
    mockApi({
      "GET /api/v1/me": json(me()),
      "GET /api/v1/auth/providers": none,
      "GET /api/v1/auth/identities": json({ items: [], hasPassword: true }),
      "GET /api/v1/auth/totp": json({ enabled, recoveryCodesRemaining: enabled ? 10 : 0 }),
      ...extra,
    });
  const section = async () => within(await screen.findByRole("region", { name: "Second factor" }));

  it("shows the secret, confirms it and shows the recovery codes once", async () => {
    const f = api(false, {
      "POST /api/v1/auth/totp/enrolment": json({ secret: "JBSWY3DPEHPK3PXP", otpauthUri: "otpauth://totp/StreamCore:ada?secret=JBSWY3DPEHPK3PXP" }),
      "POST /api/v1/auth/totp/enrolment/confirm": json({ recoveryCodes: ["AAAA-BBBB-CCCC-DDDD", "EEEE-FFFF-GGGG-HHHH"] }),
    });
    renderApp("/account");
    const s = await section();
    await userEvent.click(await s.findByRole("button", { name: "Set up authenticator" }));
    expect(await s.findByLabelText("Secret")).toHaveValue("JBSWY3DPEHPK3PXP");
    expect(s.getByLabelText("Setup address")).toHaveValue("otpauth://totp/StreamCore:ada?secret=JBSWY3DPEHPK3PXP");
    const drawn = s.getByRole("img", { name: "QR code for your authenticator app" });
    expect(drawn.querySelector("path")!.getAttribute("d")).toBe(modules("otpauth://totp/StreamCore:ada?secret=JBSWY3DPEHPK3PXP"));
    await userEvent.type(s.getByLabelText("Code from the app"), "123456");
    await userEvent.click(s.getByRole("button", { name: "Turn on" }));
    expect(await s.findByLabelText("Recovery codes")).toHaveValue("AAAA-BBBB-CCCC-DDDD\nEEEE-FFFF-GGGG-HHHH");
    expect(s.queryByLabelText("Secret")).not.toBeInTheDocument();
    expect(body(calls(f, "POST")[1]!.init)).toEqual({ code: "123456" });
  });

  it("turns off with password and code, and shows why the server refused", async () => {
    const f = api(true, { "DELETE /api/v1/auth/totp": problem(400, "Validation failed", { errors: [{ field: "code", message: "Is not correct." }] }) });
    renderApp("/account");
    const s = await section();
    await userEvent.click(await s.findByRole("button", { name: "Turn off" }));
    await userEvent.type(s.getByLabelText("Password"), "correct-horse-battery");
    await userEvent.type(s.getByLabelText("Code from the app, or a recovery code"), "000000");
    await userEvent.click(s.getByRole("button", { name: "Turn off second factor" }));
    expect(await s.findByText("Is not correct.")).toBeInTheDocument();
    expect(body(calls(f, "DELETE")[0]!.init)).toEqual({ password: "correct-horse-battery", code: "000000" });
  });

  it("makes new recovery codes with a code", async () => {
    api(true, { "POST /api/v1/auth/totp/recovery-codes": json({ recoveryCodes: ["IIII-JJJJ-KKKK-LLLL"] }) });
    renderApp("/account");
    const s = await section();
    await userEvent.click(await s.findByRole("button", { name: "New recovery codes" }));
    await userEvent.type(s.getByLabelText("Code from the app"), "123456");
    await userEvent.click(s.getByRole("button", { name: "Make new codes" }));
    expect(await s.findByLabelText("Recovery codes")).toHaveValue("IIII-JJJJ-KKKK-LLLL");
  });
});

describe("require a second factor setting", () => {
  const settings = { requireSecondApprover: false, payloadMinRole: "viewer", requireSso: false, requireMfa: false, warning: null };

  it("lets an owner turn it on and shows the server's refusal", async () => {
    const f = mockApi({
      "GET /api/v1/me": json(me()),
      "GET /api/v1/auth/providers": none,
      "GET /api/v1/workspaces/local/settings": json(settings),
      "GET /api/v1/workspaces/local/members": json({ items: [], nextCursor: null }),
      "PATCH /api/v1/workspaces/local/settings": problem(409, "Conflict", { detail: "Set up a second factor on your Account page before requiring one." }),
    });
    renderApp("/w/local/settings");
    await userEvent.click(await screen.findByRole("checkbox", { name: "Require a second factor" }));
    expect(await screen.findByText(/before requiring one/)).toBeInTheDocument();
    expect(body(calls(f, "PATCH")[0]!.init)).toEqual({ requireMfa: true });
  });
});
