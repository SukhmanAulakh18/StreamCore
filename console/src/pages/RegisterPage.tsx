import { useQuery, useQueryClient } from "@tanstack/react-query";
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
  const [setupToken, setSetupToken] = useState("");
  // True only for the first account of an installation that configured a setup token.
  const setup = useQuery({ queryKey: ["auth-setup"], queryFn: ({ signal }) => api.getSetupStatus(signal), retry: false });
  const needsToken = setup.data?.setupTokenRequired === true;

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      const me = await api.register({ email: email.trim(), password, displayName: displayName.trim(), ...(invite ? { inviteToken: invite } : {}), ...(needsToken ? { setupToken: setupToken.trim() } : {}) });
      setSetupToken("");
      qc.clear();
      qc.setQueryData(["me"], me);
      setPassword("");
      navigate(next ?? "/", { replace: true });
    } catch (e2) {
      setErr(toApiError(e2));
      setBusy(false);
      // A 403 may mean that someone else created the first account meanwhile, or that the status was never loaded.
      if (toApiError(e2).status === 403) void setup.refetch();
    }
  };

  const closed = err?.status === 403;
  const exists = err?.status === 409;
  const fieldErr = (f: string) => err?.fieldMessage(f);
  const general = !closed && !exists ? err : null;
  const loginHref = invite ? `/login?next=${encodeURIComponent(`/invite/${invite}`)}` : "/login";

  // An invite link still works while registration is closed.
  if (!invite && setup.data?.registrationOpen === false) {
    return (
      <AuthLayout title="Create account">
        <p role="status" className="text-sm">
          Registration is closed; ask for an invite. A workspace admin sends you a link, and opening it lets you create your account.
        </p>
        <p className="mt-4 text-sm text-muted">
          Already registered?{" "}
          <Link to={loginHref} className="text-accent underline">
            Sign in
          </Link>
        </p>
      </AuthLayout>
    );
  }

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
        {needsToken ? (
          <Field
            label="Setup token"
            type="password"
            name="setupToken"
            autoComplete="off"
            required
            value={setupToken}
            hint="The first account needs the one-time token from the server (the setup_token secret file)."
            onChange={(e) => setSetupToken(e.target.value)}
          />
        ) : null}
        {closed && needsToken ? (
          <p role="alert" className="text-sm text-danger">
            The setup token is missing or not correct.
          </p>
        ) : null}
        {closed && !needsToken ? (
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
        <FormError error={general} fields={["displayName", "email", "password"]} />
        <Button type="submit" variant="primary" className="w-full" disabled={busy || !email.trim() || !displayName.trim() || password.length < 12 || (needsToken && !setupToken.trim())}>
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
