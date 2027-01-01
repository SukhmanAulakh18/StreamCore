import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api } from "@/api/client";
import { Field, FormError, toApiError } from "@/components/form";
import { Button } from "@/components/ui/button";
import { browserPasskeyError, createPasskey } from "@/lib/webauthn";

/** Passkeys as a second factor (ADR-0037). Shown only while TOTP is on; nothing when passkeys are not configured. */
export function PasskeysSection() {
  const qc = useQueryClient();
  const setup = useQuery({ queryKey: ["auth-setup"], queryFn: ({ signal }) => api.getSetupStatus(signal), retry: false });
  const available = setup.data?.passkeys?.available === true;
  const list = useQuery({ queryKey: ["passkeys"], queryFn: ({ signal }) => api.listPasskeys(signal), retry: false, enabled: available, refetchOnMount: "always" });
  const [name, setName] = useState("");
  const [code, setCode] = useState("");
  const [removing, setRemoving] = useState<string | null>(null);
  const [err, setErr] = useState<unknown>(null);

  const reset = (id: string | null) => {
    setRemoving(id);
    setName("");
    setCode("");
    setErr(null);
  };
  const action = useMutation({
    mutationFn: async (id: string | null) => {
      if (id) {
        await api.removePasskey(id, code.trim());
      } else {
        const credential = await createPasskey(await api.getPasskeyCreationOptions());
        await api.addPasskey({ name: name.trim(), credential, code: code.trim() });
      }
      reset(null);
      await qc.invalidateQueries({ queryKey: ["passkeys"] });
    },
    onError: (e) => setErr(e),
  });
  const submit = (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    action.mutate(removing);
  };
  if (!available) return null;

  const browser = browserPasskeyError(err);
  const problem = err && !browser ? toApiError(err) : null;
  const codeField = (label: string) => (
    <Field label={label} name="passkeyCode" autoComplete="one-time-code" required maxLength={40} value={code} error={problem?.fieldMessage("code")} onChange={(e) => setCode(e.target.value)} />
  );

  return (
    <div className="space-y-3 border-t border-border pt-4">
      <h3 className="font-semibold">Passkeys</h3>
      <p className="text-muted">A passkey can be used instead of a code after your password. It only works on this site.</p>
      {list.isError ? <FormError error={list.error} /> : null}
      {list.data?.length ? (
        <ul className="space-y-2" aria-label="Your passkeys">
          {list.data.map((p) => (
            <li key={p.id} className="flex items-center justify-between gap-2">
              <span>
                {p.name}
                <span className="text-muted">
                  {" "}
                  added {new Date(p.createdAt).toLocaleDateString()}
                  {p.lastUsedAt ? `, last used ${new Date(p.lastUsedAt).toLocaleDateString()}` : ", never used"}
                </span>
              </span>
              <Button type="button" aria-label={`Remove ${p.name}`} onClick={() => reset(p.id)}>
                Remove
              </Button>
            </li>
          ))}
        </ul>
      ) : null}
      <form onSubmit={submit} className="max-w-sm space-y-3">
        {removing ? null : (
          <Field label="Passkey name" name="passkeyName" required maxLength={64} value={name} error={problem?.fieldMessage("name")} onChange={(e) => setName(e.target.value)} />
        )}
        {codeField(removing ? "Code from the app, or a recovery code, to remove it" : "New code from the app")}
        {browser ? (
          <p role="alert" className="text-sm text-danger">
            {browser}
          </p>
        ) : problem?.fieldMessage("credential") ? (
          <p role="alert" className="text-sm text-danger">
            {problem.fieldMessage("credential")}
          </p>
        ) : (
          <FormError error={problem && problem.fieldErrors.length === 0 ? problem : null} />
        )}
        <div className="flex gap-2">
          <Button type="submit" disabled={action.isPending || !code.trim() || (!removing && !name.trim())}>
            {removing ? "Remove passkey" : "Add passkey"}
          </Button>
          {removing ? (
            <Button type="button" onClick={() => reset(null)}>
              Cancel
            </Button>
          ) : null}
        </div>
      </form>
    </div>
  );
}
