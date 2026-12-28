import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { useNavigate } from "react-router";
import { api } from "@/api/client";
import { clearLastWorkspace } from "@/api/session";
import { AccessTokensSection } from "@/components/AccessTokensSection";
import { Field, FormError, toApiError } from "@/components/form";
import { SsoSection, useIdentities } from "@/components/SsoSection";
import { TotpSection } from "@/components/TotpSection";
import { ErrorState, Loading, PageHeader } from "@/components/states";
import { Button } from "@/components/ui/button";
import { useMe } from "@/lib/workspace";

export function signOutFlow(qc: ReturnType<typeof useQueryClient>, navigate: ReturnType<typeof useNavigate>) {
  return async () => {
    try {
      await api.logout();
    } catch {
      /* already signed out is fine; the session cookie is cleared server-side */
    }
    clearLastWorkspace();
    navigate("/login", { replace: true });
    qc.clear();
  };
}

function PasswordForm() {
  const [current, setCurrent] = useState("");
  const [next, setNext] = useState("");
  const [done, setDone] = useState(false);
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const m = useMutation({
    mutationFn: () => api.changePassword({ currentPassword: current, newPassword: next }),
    onSuccess: () => {
      setCurrent("");
      setNext("");
      setDone(true);
    },
    onError: (e) => setErr(toApiError(e)),
  });
  const submit = (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setDone(false);
    m.mutate();
  };
  const general = err && err.fieldErrors.length === 0 ? err : null;
  return (
    <form onSubmit={submit} className="max-w-sm space-y-4">
      <Field label="Current password" type="password" name="currentPassword" autoComplete="current-password" required maxLength={128} value={current} error={err?.fieldMessage("currentPassword")} onChange={(e) => setCurrent(e.target.value)} />
      <Field
        label="New password"
        type="password"
        name="newPassword"
        autoComplete="new-password"
        required
        minLength={12}
        maxLength={128}
        value={next}
        error={err?.fieldMessage("newPassword")}
        hint="12 to 128 characters. Changing it signs out your other sessions and revokes your access tokens."
        onChange={(e) => setNext(e.target.value)}
      />
      <FormError error={general} />
      {done ? (
        <p role="status" className="text-sm text-ok">
          Password changed.
        </p>
      ) : null}
      <Button type="submit" variant="primary" disabled={m.isPending || !current || next.length < 12}>
        {m.isPending ? "Changing…" : "Change password"}
      </Button>
    </form>
  );
}

export function AccountPage() {
  const me = useMe();
  const qc = useQueryClient();
  const navigate = useNavigate();
  const identities = useIdentities();
  if (me.isPending) return <Loading label="Loading account" />;
  if (me.isError) return <ErrorState error={me.error} onRetry={() => void me.refetch()} />;
  const u = me.data.user;
  return (
    <div>
      <PageHeader title="Account" sub="Your sign-in details.">
        <Button onClick={() => void signOutFlow(qc, navigate)()}>Sign out</Button>
      </PageHeader>
      <dl className="mb-8 grid max-w-sm grid-cols-[8rem_1fr] gap-y-2 text-sm">
        <dt className="text-muted">Display name</dt>
        <dd>{u.displayName}</dd>
        <dt className="text-muted">Email</dt>
        <dd>{u.email}</dd>
      </dl>
      {identities.data?.hasPassword === false ? null : (
        <>
          <h2 className="mb-3 text-base font-semibold">Change password</h2>
          <PasswordForm />
        </>
      )}
      <TotpSection hasPassword={identities.data?.hasPassword !== false} />
      <SsoSection />
      <AccessTokensSection workspaces={me.data.workspaces} />
    </div>
  );
}
