import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { Link, useNavigate, useSearchParams } from "react-router";
import { api } from "@/api/client";
import { safeNext, ssoMessage, ssoStartPath } from "@/api/session";
import { Field, FormError, toApiError } from "@/components/form";
import { Button } from "@/components/ui/button";
import { AuthLayout } from "./AuthLayout";

export function LoginPage() {
  const [params] = useSearchParams();
  const next = safeNext(params.get("next"));
  const navigate = useNavigate();
  const qc = useQueryClient();
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [err, setErr] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);

  const sso = params.get("sso");
  const providers = useQuery({ queryKey: ["sso-providers"], queryFn: ({ signal }) => api.listSsoProviders(signal), retry: false });

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      const me = await api.login({ email: email.trim(), password });
      qc.clear();
      qc.setQueryData(["me"], me);
      setPassword("");
      navigate(next ?? "/", { replace: true });
    } catch (e2) {
      setErr(toApiError(e2));
      setBusy(false);
    }
  };

  const wrong = err && (err as { status?: number }).status === 401;
  return (
    <AuthLayout title="Sign in" sub="Use your StreamCore account.">
      {sso ? (
        <p role="alert" className="mb-4 text-sm text-danger">
          {ssoMessage(sso)}
        </p>
      ) : null}
      <form onSubmit={(e) => void submit(e)} className="space-y-4">
        <Field label="Email" type="email" name="email" autoComplete="email" required autoFocus value={email} maxLength={254} onChange={(e) => setEmail(e.target.value)} />
        <Field label="Password" type="password" name="password" autoComplete="current-password" required value={password} maxLength={128} onChange={(e) => setPassword(e.target.value)} />
        {wrong ? (
          <p role="alert" className="text-sm text-danger">
            Wrong email or password.
          </p>
        ) : (
          <FormError error={err} />
        )}
        <Button type="submit" variant="primary" className="w-full" disabled={busy || !email.trim() || !password}>
          {busy ? "Signing in…" : "Sign in"}
        </Button>
      </form>
      {providers.data?.items?.length ? (
        <div className="mt-4 space-y-2 border-t border-border pt-4">
          {providers.data.items.map((p) => (
            <Button key={p.id} asChild className="w-full">
              <a href={ssoStartPath(p.id)}>Sign in with {p.displayName}</a>
            </Button>
          ))}
        </div>
      ) : null}
      <p className="mt-4 text-sm text-muted">
        No account?{" "}
        <Link to={next ? `/register?next=${encodeURIComponent(next)}` : "/register"} className="text-accent underline">
          Create one
        </Link>
      </p>
    </AuthLayout>
  );
}
