import { useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api } from "@/api/client";
import { Field, FormError, toApiError } from "@/components/form";
import { Button } from "@/components/ui/button";

const FIELDS = ["displayName", "email", "currentPassword"] as const;

/** Display name for anyone; a new email needs the current password, so single sign-on accounts cannot change it. */
export function ProfileForm({ user, hasPassword }: { user: { displayName: string; email: string }; hasPassword: boolean }) {
  const qc = useQueryClient();
  const [name, setName] = useState(user.displayName);
  const [email, setEmail] = useState(user.email);
  const [password, setPassword] = useState("");
  const [saved, setSaved] = useState(false);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const newName = name.trim() !== user.displayName;
  const newEmail = hasPassword && email.trim().toLowerCase() !== user.email;

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setSaved(false);
    setBusy(true);
    try {
      const after = await api.updateMe({
        ...(newName ? { displayName: name.trim() } : {}),
        ...(newEmail ? { email: email.trim(), currentPassword: password } : {}),
      });
      await qc.invalidateQueries({ queryKey: ["me"] });
      setName(after.displayName);
      setEmail(after.email);
      setPassword("");
      setSaved(true);
    } catch (e2) {
      setErr(toApiError(e2));
    } finally {
      setBusy(false);
    }
  };

  return (
    <form onSubmit={(e) => void submit(e)} aria-label="Profile" className="mb-8 max-w-sm space-y-4" noValidate>
      <Field label="Display name" required maxLength={100} value={name} error={err?.fieldMessage("displayName")} onChange={(e) => setName(e.target.value)} />
      <Field
        label="Email"
        type="email"
        maxLength={254}
        disabled={!hasPassword}
        value={email}
        error={err?.fieldMessage("email")}
        hint={hasPassword ? undefined : "This account signs in with single sign-on and has no password, so its email cannot be changed here."}
        onChange={(e) => setEmail(e.target.value)}
      />
      {newEmail ? (
        <Field
          label="Password to confirm the new email"
          type="password"
          autoComplete="current-password"
          maxLength={128}
          value={password}
          error={err?.fieldMessage("currentPassword")}
          hint="Changing the email signs out your other sessions."
          onChange={(e) => setPassword(e.target.value)}
        />
      ) : null}
      <FormError error={err} fields={FIELDS} />
      {saved ? (
        <p role="status" className="text-sm text-ok">
          Saved.
        </p>
      ) : null}
      <Button type="submit" disabled={busy || !(newName || newEmail) || !name.trim() || (newEmail && !password)}>
        {busy ? "Saving…" : "Save changes"}
      </Button>
    </form>
  );
}
