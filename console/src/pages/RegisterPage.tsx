import { useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { Link, useNavigate, useSearchParams } from "react-router";
import { api } from "@/api/client";
import { safeNext } from "@/api/session";
import { Field, FormError, toApiError } from "@/components/form";
import { Button } from "@/components/ui/button";
import { AuthLayout } from "./AuthLayout";

export function RegisterPage() {
  const [params] = useSearchParams();
  const invite = params.get("invite") ?? undefined;
  const next = safeNext(params.get("next"));
  const navigate = useNavigate();
  const qc = useQueryClient();
  const [displayName, setDisplayName] = useState("");
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [busy, setBusy] = useState(false);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      const me = await api.register({ email: email.trim(), password, displayName: displayName.trim(), ...(invite ? { inviteToken: invite } : {}) });
      qc.clear();
      qc.setQueryData(["me"], me);
      setPassword("");
      navigate(next ?? "/", { replace: true });
    } catch (e2) {
      setErr(toApiError(e2));
      setBusy(false);
    }
  };

  const closed = err?.status === 403;
  const exists = err?.status === 409;
  const fieldErr = (f: string) => err?.fieldMessage(f);
  const general = err && !closed && !exists && err.fieldErrors.length === 0 ? err : null;
  const loginHref = invite ? `/login?next=${encodeURIComponent(`/invite/${invite}`)}` : "/login";

  return (
    <AuthLayout title="Create account" sub={invite ? "You are registering with an invite link." : undefined}>
      <form onSubmit={(e) => void submit(e)} className="space-y-4">
        <Field label="Display name" name="displayName" autoComplete="name" required autoFocus maxLength={100} value={displayName} error={fieldErr("displayName")} onChange={(e) => setDisplayName(e.target.value)} />
        <Field label="Email" type="email" name="email" autoComplete="email" required maxLength={254} value={email} error={fieldErr("email")} onChange={(e) => setEmail(e.target.value)} />
        <Field
          label="Password"
          type="password"
          name="password"
          autoComplete="new-password"
          required
          minLength={12}
          maxLength={128}
          value={password}
          error={fieldErr("password")}
          hint="12 to 128 characters. Common passwords are rejected."
          onChange={(e) => setPassword(e.target.value)}
        />
        {closed ? (
          <p role="alert" className="text-sm text-danger">
            Registration is closed on this installation. Ask a workspace admin for an invite link, then open it to create your account.
          </p>
        ) : null}
        {exists ? (
          <p role="alert" className="text-sm text-danger">
            An account with this email already exists.{" "}
            <Link to={loginHref} className="underline">
              Sign in instead
            </Link>
            .
          </p>
        ) : null}
        <FormError error={general} />
        <Button type="submit" variant="primary" className="w-full" disabled={busy || !email.trim() || !displayName.trim() || password.length < 12}>
          {busy ? "Creating…" : "Create account"}
        </Button>
      </form>
      <p className="mt-4 text-sm text-muted">
        Already registered?{" "}
        <Link to={loginHref} className="text-accent underline">
          Sign in
        </Link>
      </p>
    </AuthLayout>
  );
}
