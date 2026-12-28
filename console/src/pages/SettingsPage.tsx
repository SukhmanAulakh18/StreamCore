import { useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api } from "@/api/client";
import { DeleteWorkspaceSection } from "@/components/DeleteWorkspaceSection";
import { Field, FormError, toApiError } from "@/components/form";
import { GuardrailsSection } from "@/components/GuardrailsSection";
import { ScimSection } from "@/components/ScimSection";
import { PageHeader } from "@/components/states";
import { Button } from "@/components/ui/button";
import { WebhooksSection } from "@/components/WebhooksSection";
import { atLeast, useMe, useRole, useWs } from "@/lib/workspace";

/** Owner only in the console. */
function RenameSection() {
  const ws = useWs();
  const me = useMe();
  const qc = useQueryClient();
  const current = me.data?.workspaces.find((m) => m.workspace.slug === ws)?.workspace.name ?? "";
  const [name, setName] = useState(current);
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [saved, setSaved] = useState(false);
  const [busy, setBusy] = useState(false);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setSaved(false);
    setBusy(true);
    try {
      await api.renameWorkspace(ws, name.trim());
      await qc.invalidateQueries({ queryKey: ["me"] });
      setSaved(true);
    } catch (e2) {
      setErr(toApiError(e2));
    } finally {
      setBusy(false);
    }
  };
  return (
    <section aria-label="Workspace name" className="max-w-md">
      <h2 className="mb-1 text-base font-semibold">Workspace name</h2>
      <p className="mb-3 text-sm text-muted">
        The address stays <code className="font-mono break-all">/w/{ws}</code>.
      </p>
      <form onSubmit={(e) => void submit(e)} className="space-y-3" noValidate>
        <Field label="Name" required maxLength={100} value={name} error={err?.fieldMessage("name")} onChange={(e) => setName(e.target.value)} />
        <FormError error={err} fields={["name"]} />
        {saved ? (
          <p role="status" className="text-sm text-ok">
            Name saved.
          </p>
        ) : null}
        <Button type="submit" disabled={busy || !name.trim() || name.trim() === current}>
          {busy ? "Saving…" : "Rename workspace"}
        </Button>
      </form>
    </section>
  );
}

export function SettingsPage() {
  const role = useRole();
  const admin = role !== undefined && atLeast(role, "admin");
  return (
    <div>
      <PageHeader title="Settings" sub="Settings of this workspace. Your own sign-in settings are on the Account page." />
      {role === "owner" ? <RenameSection /> : null}
      <GuardrailsSection />
      {admin ? <WebhooksSection /> : null}
      {admin ? <ScimSection /> : null}
      {role === "owner" ? <DeleteWorkspaceSection /> : null}
    </div>
  );
}
