// Passkeys (ADR-0037): the API speaks the JSON form of WebAuthn (binary fields as unpadded base64url),
// navigator.credentials speaks ArrayBuffers.
import type { PasskeyCreationOptions, PasskeyCredential, PasskeyRequestOptions } from "@/api/types";

export function toBase64Url(buffer: ArrayBuffer): string {
  return btoa(String.fromCharCode(...new Uint8Array(buffer))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function fromBase64Url(text: string): Uint8Array<ArrayBuffer> {
  return Uint8Array.from(atob(text.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0));
}

const descriptors = (list: { id: string }[]) => list.map((d) => ({ type: "public-key" as const, id: fromBase64Url(d.id) }));

export async function createPasskey(o: PasskeyCreationOptions): Promise<PasskeyCredential> {
  const c = (await navigator.credentials.create({
    publicKey: {
      ...o,
      challenge: fromBase64Url(o.challenge),
      user: { ...o.user, id: fromBase64Url(o.user.id) },
      excludeCredentials: descriptors(o.excludeCredentials),
    },
  })) as PublicKeyCredential | null;
  if (!c) throw new DOMException("No passkey was made.", "NotAllowedError");
  const r = c.response as AuthenticatorAttestationResponse;
  return {
    id: c.id,
    rawId: toBase64Url(c.rawId),
    type: "public-key",
    response: { clientDataJSON: toBase64Url(r.clientDataJSON), attestationObject: toBase64Url(r.attestationObject) },
  };
}

export async function getPasskey(o: PasskeyRequestOptions): Promise<PasskeyCredential> {
  const c = (await navigator.credentials.get({
    publicKey: { ...o, challenge: fromBase64Url(o.challenge), allowCredentials: descriptors(o.allowCredentials) },
  })) as PublicKeyCredential | null;
  if (!c) throw new DOMException("No passkey was chosen.", "NotAllowedError");
  const r = c.response as AuthenticatorAssertionResponse;
  return {
    id: c.id,
    rawId: toBase64Url(c.rawId),
    type: "public-key",
    response: {
      clientDataJSON: toBase64Url(r.clientDataJSON),
      authenticatorData: toBase64Url(r.authenticatorData),
      signature: toBase64Url(r.signature),
      ...(r.userHandle ? { userHandle: toBase64Url(r.userHandle) } : {}),
    },
  };
}

/** What to show when the browser, not the server, refused; null for other errors. */
export function browserPasskeyError(e: unknown): string | null {
  if (!(e instanceof DOMException)) return null;
  if (e.name === "InvalidStateError") return "This device already has a passkey for this account.";
  return "The browser did not use a passkey. It may have been cancelled or timed out.";
}
