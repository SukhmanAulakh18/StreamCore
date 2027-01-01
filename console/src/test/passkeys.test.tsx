import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { fromBase64Url, toBase64Url } from "@/lib/webauthn";
import { calls, json, me, mockApi, problem, renderApp } from "./helpers";

const create = vi.fn();
const get = vi.fn();

beforeEach(() => {
  localStorage.clear();
  create.mockReset();
  get.mockReset();
  Object.defineProperty(navigator, "credentials", { configurable: true, value: { create, get } });
});
afterEach(() => {
  vi.unstubAllGlobals();
  Reflect.deleteProperty(navigator, "credentials");
});

const bytes = (...n: number[]) => new Uint8Array(n).buffer;
const body = (init: RequestInit) => JSON.parse(String(init.body)) as unknown;
const none = json({ items: [] });

async function password() {
  await userEvent.type(await screen.findByLabelText("Email"), "ada@example.com");
  await userEvent.type(screen.getByLabelText("Password"), "correct-horse-battery");
  await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
}

describe("base64url", () => {
  it("round trips without padding or URL-unsafe characters", () => {
    const text = toBase64Url(bytes(251, 255, 190, 1));
    expect(text).toBe("-_--AQ");
    expect([...fromBase64Url(text)]).toEqual([251, 255, 190, 1]);
  });
});

describe("signing in with a passkey", () => {
  const options = { challenge: "AQID", rpId: "localhost", allowCredentials: [{ type: "public-key", id: "BAUG" }], userVerification: "required", timeout: 300000 };
  const login = (passkey: boolean, second: Response = json(me())) =>
    mockApi({
      "GET /api/v1/auth/providers": none,
      "POST /api/v1/auth/login": json({ secondFactorRequired: true, passkey }, 202),
      "POST /api/v1/auth/login/passkey/options": json(options),
      "POST /api/v1/auth/login/passkey": second,
      "GET /api/v1/me": json(me()),
    });
  const assertion = {
    id: "BAUG",
    rawId: bytes(4, 5, 6),
    response: { clientDataJSON: bytes(1), authenticatorData: bytes(2), signature: bytes(3), userHandle: null },
  };

  it("sends the assertion as base64url", async () => {
    get.mockResolvedValue(assertion);
    const f = login(true);
    renderApp("/login?next=%2Faccount");
    await password();
    await userEvent.click(await screen.findByRole("button", { name: "Use a passkey" }));
    await waitFor(() => expect(screen.getByTestId("location").textContent).toBe("/account"));
    const asked = get.mock.calls[0]![0] as CredentialRequestOptions;
    expect([...(asked.publicKey!.challenge as Uint8Array)]).toEqual([1, 2, 3]);
    expect(body(calls(f, "POST").at(-1)!.init)).toEqual({
      credential: { id: "BAUG", rawId: "BAUG", type: "public-key", response: { clientDataJSON: "AQ", authenticatorData: "Ag", signature: "Aw" } },
    });
  });

  it("is not offered without a passkey", async () => {
    login(false);
    renderApp("/login");
    await password();
    await screen.findByLabelText("Code");
    expect(screen.queryByRole("button", { name: "Use a passkey" })).toBeNull();
  });

  it("says when the browser or the server refuses", async () => {
    get.mockRejectedValueOnce(new DOMException("no", "NotAllowedError")).mockResolvedValue(assertion);
    login(true, problem(401, "Unauthorized", { type: "https://streamcore.dev/problems/invalid-passkey" }));
    renderApp("/login");
    await password();
    await userEvent.click(await screen.findByRole("button", { name: "Use a passkey" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("cancelled");
    await userEvent.click(screen.getByRole("button", { name: "Use a passkey" }));
    await waitFor(() => expect(screen.getByRole("alert")).toHaveTextContent("not accepted"));
  });
});

describe("passkeys on the account page", () => {
  const passkey = { id: "p1", name: "Laptop", createdAt: "2027-01-01T00:00:00Z", lastUsedAt: null };
  const api = (enabled: boolean, available: boolean) =>
    mockApi({
      "GET /api/v1/me": json(me()),
      "GET /api/v1/auth/providers": none,
      "GET /api/v1/auth/identities": json({ items: [], hasPassword: true }),
      "GET /api/v1/auth/totp": json({ enabled, recoveryCodesRemaining: enabled ? 10 : 0 }),
      "GET /api/v1/auth/setup": json({ setupTokenRequired: false, registrationOpen: false, passkeys: { available } }),
      "GET /api/v1/me/second-factor/passkeys": json([passkey]),
      "POST /api/v1/me/second-factor/passkeys/options": json({
        challenge: "AQID",
        rp: { id: "localhost", name: "StreamCore" },
        user: { id: "BAUG", name: "ada@example.com", displayName: "ada@example.com" },
        pubKeyCredParams: [{ type: "public-key", alg: -7 }],
        excludeCredentials: [],
        authenticatorSelection: { residentKey: "preferred", userVerification: "required" },
        attestation: "none",
        timeout: 300000,
      }),
      "POST /api/v1/me/second-factor/passkeys": json(passkey, 201),
      "DELETE /api/v1/me/second-factor/passkeys/p1": new Response(null, { status: 204 }),
    });

  it("adds one with a name and a code", async () => {
    create.mockResolvedValue({ id: "BwgJ", rawId: bytes(7, 8, 9), response: { clientDataJSON: bytes(1), attestationObject: bytes(2) } });
    const f = api(true, true);
    renderApp("/account");
    await userEvent.type(await screen.findByLabelText("Passkey name"), "Phone");
    await userEvent.type(screen.getByLabelText("New code from the app"), "123456");
    await userEvent.click(screen.getByRole("button", { name: "Add passkey" }));
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(2));
    expect(body(calls(f, "POST")[1]!.init)).toEqual({
      name: "Phone",
      code: "123456",
      credential: { id: "BwgJ", rawId: "BwgJ", type: "public-key", response: { clientDataJSON: "AQ", attestationObject: "Ag" } },
    });
  });

  it("removes one with a code", async () => {
    const f = api(true, true);
    renderApp("/account");
    await userEvent.click(await screen.findByRole("button", { name: "Remove Laptop" }));
    await userEvent.type(screen.getByLabelText(/to remove it/), "123456");
    await userEvent.click(screen.getByRole("button", { name: "Remove passkey" }));
    await waitFor(() => expect(calls(f, "DELETE")).toHaveLength(1));
    expect(body(calls(f, "DELETE")[0]!.init)).toEqual({ code: "123456" });
  });

  it.each([
    ["passkeys are not configured", true, false],
    ["the second factor is off", false, true],
  ])("is hidden when %s", async (_why, enabled, available) => {
    api(enabled, available);
    renderApp("/account");
    await screen.findByText(enabled ? /recovery codes left/ : /^Off\./);
    expect(screen.queryByRole("heading", { name: "Passkeys" })).toBeNull();
  });
});
