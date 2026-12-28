import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { api } from "@/api/client";
import type { Role, WorkspaceSettings } from "@/api/types";
import { errorMessage } from "@/components/form";
import { ErrorState, Loading } from "@/components/states";
import { Select } from "@/components/ui/select";
import { ROLES, useRole, useWs } from "@/lib/workspace";

/** Workspace guardrails (ADR-0026, ADR-0028). Everyone sees them; only an owner changes them (the server enforces it). */
export function GuardrailsSection() {
  const ws = useWs();
  const isOwner = useRole() === "owner";
  const qc = useQueryClient();
  const [notice, setNotice] = useState<string | null>(null);
  // What was asked for and not yet answered: shown at once, dropped again (rolled back) if the server refuses.
  const [pending, setPending] = useState<Partial<WorkspaceSettings>>({});
  const [saved, setSaved] = useState(false);
  const q = useQuery({ queryKey: ["settings", ws], queryFn: ({ signal }) => api.getSettings(ws, signal) });

  const providers = useQuery({ queryKey: ["sso-providers"], queryFn: ({ signal }) => api.listSsoProviders(signal), retry: false });
  const save = async (change: Partial<Pick<WorkspaceSettings, "requireSecondApprover" | "payloadMinRole" | "requireSso" | "requireMfa" | "modelProposals">>) => {
    setNotice(null);
    setSaved(false);
    setPending((p) => ({ ...p, ...change }));
    try {
      qc.setQueryData(["settings", ws], await api.updateSettings(ws, change));
      setSaved(true);
    } catch (e) {
      setNotice(`Not saved. ${errorMessage(e)}`);
    }
    setPending((p) => Object.fromEntries(Object.entries(p).filter(([k]) => !(k in change))));
  };
  const saving = Object.keys(pending).length > 0;
  const shown = q.data && { ...q.data, ...pending };

  return (
    <section className="mt-10" aria-label="Guardrails">
      <h2 className="mb-1 text-base font-semibold">Guardrails</h2>
      <p className="mb-3 text-sm text-muted">{isOwner ? "Apply to everyone in this workspace." : "Only an owner can change these."}</p>
      {notice ? (
        <p role="alert" className="mb-3 rounded-md border border-danger/40 bg-danger-soft px-3 py-2 text-sm text-danger">
          {notice}
        </p>
      ) : null}
      <p role="status" aria-live="polite" className="mb-2 min-h-5 text-sm text-muted">
        {saving ? "Saving…" : saved ? <span className="text-ok">Saved</span> : null}
      </p>
      {q.isPending ? (
        <Loading label="Loading guardrails" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : (
        <div className="space-y-4 text-sm">
          <label className="flex items-center gap-2">
            <input type="checkbox" checked={shown!.requireSecondApprover} disabled={!isOwner || "requireSecondApprover" in pending} onChange={(e) => void save({ requireSecondApprover: e.target.checked })} />
            Require a second admin to approve production replays
          </label>
          <div>
            <label className="flex items-center gap-2">
              <input type="checkbox" checked={Boolean(shown!.modelProposals)} disabled={!isOwner || "modelProposals" in pending} onChange={(e) => void save({ modelProposals: e.target.checked })} />
              Let the diagnosis model propose replays
            </label>
            <p className="mt-1 text-muted">
              A proposal is unverified and runs nothing: an operator plans it and the replay is approved like any other. Into a production cluster it also needs the second admin setting above.
            </p>
          </div>
          {isOwner && (providers.data?.items?.length || shown!.requireSso) ? (
            <div>
              <label className="flex items-center gap-2">
                <input type="checkbox" checked={Boolean(shown!.requireSso)} disabled={"requireSso" in pending} onChange={(e) => void save({ requireSso: e.target.checked })} />
                Require single sign-on
              </label>
              <p className="mt-1 text-muted">Members who signed in with a password are refused. Owners keep password access, which is audited. Access tokens and API keys are not affected.</p>
            </div>
          ) : null}
          {isOwner ? (
            <div>
              <label className="flex items-center gap-2">
                <input type="checkbox" checked={Boolean(shown!.requireMfa)} disabled={"requireMfa" in pending} onChange={(e) => void save({ requireMfa: e.target.checked })} />
                Require a second factor
              </label>
              <p className="mt-1 text-muted">
                Members who signed in without one are refused; single sign-on counts. Owners keep access, which is audited. Access tokens and API keys are not affected. Set up your own on the Account page first.
              </p>
            </div>
          ) : null}
          {q.data.warning ? (
            <p role="status" className="rounded-md border border-warn/40 bg-warn-soft px-3 py-2 text-warn">
              {q.data.warning}
            </p>
          ) : null}
          <div className="flex flex-wrap items-center gap-2">
            <span>Lowest role that sees record keys and values</span>
            {isOwner ? (
              <Select label="Lowest role that sees payloads" value={shown!.payloadMinRole} options={ROLES.map((r) => ({ value: r, label: r }))} onValueChange={(r) => void save({ payloadMinRole: r as Role })} />
            ) : (
              <strong>{q.data.payloadMinRole}</strong>
            )}
          </div>
        </div>
      )}
    </section>
  );
}
