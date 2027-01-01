import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { Link, useNavigate, useSearchParams } from "react-router";
import { api } from "@/api/client";
import type { Me } from "@/api/types";
import { safeNext, ssoMessage, ssoStartPath } from "@/api/session";
import { browserPasskeyError, getPasskey } from "@/lib/webauthn";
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

  const [step, setStep] = useState<"password" | "code" | "recovery">("password");
  const [code, setCode] = useState("");
  const [passkey, setPasskey] = useState(false);
  const [passkeyFailure, setPasskeyFailure] = useState<string | null>(null);
  const sso = params.get("sso");
  const providers = useQuery({ queryKey: ["sso-providers"], queryFn: ({ signal }) => api.listSsoProviders(signal), retry: false });

  // With registration closed, only an invite link leads to the registration form.
  const setup = useQuery({ queryKey: ["auth-setup"], queryFn: ({ signal }) => api.getSetupStatus(signal), retry: false });
  const invite = next?.match(/^\/invite\/([^/?#]+)/)?.[1];
  const registerHref = setup.data?.registrationOpen === false ? (invite ? `/register?invite=${invite}` : null) : next ? `/register?next=${encodeURIComponent(next)}` : "/register";

  const signedIn = (me: Me) => {
    qc.clear();
    qc.setQueryData(["me"], me);
    navigate(next ?? "/", { replace: true });
  };
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      const r = await api.login({ email: email.trim(), password });
      setPassword("");
      if ("secondFactorRequired" in r) {
        setCode("");
        setPasskey(r.passkey === true);
        setPasskeyFailure(null);
        setStep("code");
        setBusy(false);
      } else {
        signedIn(r);
      }
    } catch (e2) {
      setErr(toApiError(e2));
      setBusy(false);
    }
  };
  const submitCode = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setPasskeyFailure(null);
    setBusy(true);
    try {
      signedIn(await api.loginSecondFactor(step === "code" ? { code: code.trim() } : { recoveryCode: code.trim() }));
    } catch (e2) {
      const problem = toApiError(e2);
      setErr(problem);
      setCode("");
      setBusy(false);
      if (problem.type?.endsWith("/login-expired")) setStep("password");
    }
  };
  const usePasskey = async () => {
    setErr(null);
    setPasskeyFailure(null);
    setBusy(true);
    try {
      signedIn(await api.loginPasskey(await getPasskey(await api.getPasskeyLoginOptions())));
    } catch (e2) {
      setBusy(false);
      const browser = browserPasskeyError(e2);
      if (browser) {
        setPasskeyFailure(browser);
        return;
      }
      const problem = toApiError(e2);
      if (problem.type?.endsWith("/login-expired")) {
        setErr(problem);
        setStep("password");
      } else if (problem.type?.endsWith("/invalid-passkey")) {
        setPasskeyFailure("That passkey was not accepted.");
      } else {
        setErr(problem);
      }
    }
  };
  const failure = err as ReturnType<typeof toApiError> | null;
  const expired = failure?.type?.endsWith("/login-expired");
  const wrong = failure?.status === 401 && !expired;
  if (step !== "password") {
    const recovery = step === "recovery";
    return (
      <AuthLayout title="Second factor" sub={recovery ? "Enter one of your recovery codes." : "Enter the code from your authenticator app."}>
        <form onSubmit={(e) => void submitCode(e)} className="space-y-4">
          <Field
            key={step}
            label={recovery ? "Recovery code" : "Code"}
            name={recovery ? "recoveryCode" : "code"}
            autoComplete="one-time-code"
            inputMode={recovery ? "text" : "numeric"}
            required
            autoFocus
            value={code}
            maxLength={40}
            onChange={(e) => setCode(e.target.value)}
          />
          {wrong ? (
            <p role="alert" className="text-sm text-danger">
              That code is not correct.
            </p>
          ) : (
            <FormError error={err} />
          )}
          <Button type="submit" variant="primary" className="w-full" disabled={busy || !code.trim()}>
            {busy ? "Checking…" : "Verify"}
          </Button>
        </form>
        {passkey ? (
          <div className="mt-4 space-y-2">
            <Button type="button" className="w-full" disabled={busy} onClick={() => void usePasskey()}>
              Use a passkey
            </Button>
            {passkeyFailure ? (
              <p role="alert" className="text-sm text-danger">
                {passkeyFailure}
              </p>
            ) : null}
          </div>
        ) : null}
        <p className="mt-4 text-sm">
          <button
            type="button"
            className="text-accent underline"
            onClick={() => {
              setErr(null);
              setCode("");
              setStep(recovery ? "code" : "recovery");
            }}
          >
            {recovery ? "Use an authenticator code" : "Use a recovery code"}
          </button>
        </p>
      </AuthLayout>
    );
  }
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
        {expired ? (
          <p role="alert" className="text-sm text-danger">
            That sign-in expired. Enter your email and password again.
          </p>
        ) : wrong ? (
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
      <p className="mt-3 text-sm">
        <Link to="/reset-password" className="text-accent underline">
          Forgot your password?
        </Link>
      </p>
      {providers.data?.items?.length ? (
        <div className="mt-4 space-y-2 border-t border-border pt-4">
          {providers.data.items.map((p) => (
            <Button key={p.id} asChild className="w-full">
              <a href={ssoStartPath(p.id)}>Sign in with {p.displayName}</a>
            </Button>
          ))}
        </div>
      ) : null}
      {registerHref ? (
        <p className="mt-4 text-sm text-muted">
          No account?{" "}
          <Link to={registerHref} className="text-accent underline">
            Create one
          </Link>
        </p>
      ) : null}
    </AuthLayout>
  );
}
