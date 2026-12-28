import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router";
import { api, ApiError } from "@/api/client";
import { FormError, toApiError } from "@/components/form";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { fmtTime } from "@/lib/utils";
import { useMe } from "@/lib/workspace";
import { AuthLayout } from "./AuthLayout";

export function InvitePage() {
  const { token = "" } = useParams();
  const navigate = useNavigate();
  const qc = useQueryClient();
  const invite = useQuery({ queryKey: ["invite", token], queryFn: ({ signal }) => api.getInvite(token, signal), retry: false });
  // The preview says whether there is a session, so a signed-out visitor causes no failing /me request.
  const me = useMe({ enabled: invite.data?.signedIn === true });
  const signedIn = !!me.data;
  const [err, setErr] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);

  const join = async () => {
    setErr(null);
    setBusy(true);
    try {
      const m = await api.acceptInvite(token);
      await qc.invalidateQueries({ queryKey: ["me"] });
      navigate(`/w/${encodeURIComponent(m.workspace.slug)}`, { replace: true });
    } catch (e) {
      setErr(toApiError(e));
      setBusy(false);
    }
  };

  if (invite.isPending || me.isLoading) {
    return (
      <AuthLayout title="Invite">
        <p role="status" className="text-sm text-muted">
          Checking invite…
        </p>
      </AuthLayout>
    );
  }
  if (invite.isError) {
    const gone = invite.error instanceof ApiError && invite.error.status === 404;
    return (
      <AuthLayout title="Invite not valid">
        <p role="alert" className="text-sm">
          {gone ? "This invite link is unknown, already used, revoked or expired. Ask for a new one." : "The invite could not be checked. Try again later."}
        </p>
        <p className="mt-4 text-sm">
          <Link to="/" className="text-accent underline">
            Go to StreamCore
          </Link>
        </p>
      </AuthLayout>
    );
  }
  const p = invite.data;
  const nextHere = encodeURIComponent(`/invite/${token}`);
  const conflict = err instanceof ApiError && err.status === 409;
  return (
    <AuthLayout title="You are invited" sub="Join a StreamCore workspace.">
      <dl className="space-y-1 text-sm">
        <div className="flex justify-between gap-3">
          <dt className="text-muted">Workspace</dt>
          <dd className="font-medium">{p.workspaceName}</dd>
        </div>
        <div className="flex justify-between gap-3">
          <dt className="text-muted">Role</dt>
          <dd>
            <Badge tone="accent">{p.role}</Badge>
          </dd>
        </div>
        <div className="flex justify-between gap-3">
          <dt className="text-muted">Expires</dt>
          <dd className="num">{fmtTime(p.expiresAt)}</dd>
        </div>
      </dl>
      <div className="mt-5 space-y-3">
        {signedIn ? (
          <>
            <p className="text-sm text-muted">
              Signed in as <strong className="text-fg">{me.data.user.email}</strong>.
            </p>
            {conflict ? (
              <p role="alert" className="text-sm text-danger">
                You are already a member of this workspace.
              </p>
            ) : (
              <FormError error={err} />
            )}
            <Button variant="primary" className="w-full" disabled={busy} onClick={() => void join()}>
              {busy ? "Joining…" : "Join"}
            </Button>
          </>
        ) : (
          <>
            <Button asChild variant="primary" className="w-full">
              <Link to={`/register?invite=${encodeURIComponent(token)}`}>Create an account to join</Link>
            </Button>
            <p className="text-sm text-muted">
              Already have an account?{" "}
              <Link to={`/login?next=${nextHere}`} className="text-accent underline">
                Sign in
              </Link>
            </p>
          </>
        )}
      </div>
    </AuthLayout>
  );
}
