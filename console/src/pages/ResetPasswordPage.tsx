import { useState, type FormEvent } from "react";
import { Link, useLocation } from "react-router";
import { api } from "@/api/client";
import { Field, FormError, toApiError } from "@/components/form";
import { Button } from "@/components/ui/button";
import { AuthLayout } from "./AuthLayout";

const DOC_URL = "https://github.com/SukhmanAulakh18/StreamCore/blob/main/docs/auth/mfa.md#password-reset";

/**
 * With `#token=...` (a link the installation's operator printed): choose a new password. Without one: how to get a link.
 * There is no outgoing email.
 */
export function ResetPasswordPage() {
  const token = new URLSearchParams(useLocation().hash.slice(1)).get("token");
  const [password, setPassword] = useState("");
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [busy, setBusy] = useState(false);
  const [done, setDone] = useState(false);

  const signIn = (
    <p className="mt-4 text-sm">
      <Link to="/login" className="text-accent underline">
        Back to sign in
      </Link>
    </p>
  );

  if (!token) {
    return (
      <AuthLayout title="Forgot your password?">
        <p className="text-sm">
          StreamCore sends no email. Ask the person who runs this installation for a password reset link: they create it on
          the server, and it works once, for 30 minutes.
        </p>
        <p className="mt-3 text-sm">
          <a href={DOC_URL} target="_blank" rel="noreferrer" className="text-accent underline">
            How the operator creates a reset link
          </a>
        </p>
        {signIn}
      </AuthLayout>
    );
  }

  if (done) {
    return (
      <AuthLayout title="Password changed">
        <p role="status" className="text-sm">
          Sign in with your new password. Every earlier session has ended.
        </p>
        {signIn}
      </AuthLayout>
    );
  }

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      await api.resetPassword({ token, newPassword: password });
      setPassword("");
      setDone(true);
    } catch (e2) {
      setErr(toApiError(e2));
    } finally {
      setBusy(false);
    }
  };

  const linkError = err?.fieldMessage("token");
  const general = err && err.fieldErrors.length === 0 ? err : null;
  return (
    <AuthLayout title="Choose a new password">
      <form onSubmit={(e) => void submit(e)} className="space-y-4">
        <Field
          label="New password"
          type="password"
          name="newPassword"
          autoComplete="new-password"
          required
          autoFocus
          minLength={12}
          maxLength={128}
          value={password}
          error={err?.fieldMessage("newPassword")}
          hint="12 to 128 characters. Common passwords are rejected."
          onChange={(e) => setPassword(e.target.value)}
        />
        {linkError ? (
          <p role="alert" className="text-sm text-danger">
            {linkError} Ask the operator for a new one.
          </p>
        ) : null}
        <FormError error={general} />
        <Button type="submit" variant="primary" disabled={busy}>
          Set password
        </Button>
      </form>
      {signIn}
    </AuthLayout>
  );
}
