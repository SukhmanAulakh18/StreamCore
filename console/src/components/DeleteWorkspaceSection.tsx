import { useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { useNavigate } from "react-router";
import { api } from "@/api/client";
import { clearLastWorkspace } from "@/api/session";
import type { Me } from "@/api/types";
import { Field, FormError, toApiError } from "@/components/form";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { useMe, useWs } from "@/lib/workspace";

/** Owner only. The name is typed, and the server checks it too (ADR-0033). */
export function DeleteWorkspaceSection() {
  const ws = useWs();
  const me = useMe();
  const qc = useQueryClient();
  const navigate = useNavigate();
  const name = me.data?.workspaces.find((m) => m.workspace.slug === ws)?.workspace.name ?? "";
  const [open, setOpen] = useState(false);
  const [typed, setTyped] = useState("");
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [busy, setBusy] = useState(false);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (typed !== name) return;
    setErr(null);
    setBusy(true);
    try {
      await api.deleteWorkspace(ws, typed);
      clearLastWorkspace();
      qc.setQueryData<Me>(["me"], (old) => old && { ...old, workspaces: old.workspaces.filter((m) => m.workspace.slug !== ws) });
      navigate("/", { replace: true, state: { notice: `Workspace ${name} was deleted.` } });
    } catch (e2) {
      setErr(toApiError(e2));
      setBusy(false);
    }
  };

  return (
    <section aria-label="Danger zone" className="mt-10 rounded-md border border-danger/40 p-4">
      <h2 className="mb-1 text-base font-semibold">Danger zone</h2>
      <p className="mb-3 text-sm text-muted">
        Deleting a workspace removes its clusters and their credentials, reports, replays, offset resets, lab runs, webhooks, tokens, API keys, invites and members. Kafka is not changed, and the audit log is kept.
      </p>
      <Dialog
        open={open}
        onOpenChange={(o) => {
          setOpen(o);
          setTyped("");
          setErr(null);
        }}
      >
        <DialogTrigger asChild>
          <Button variant="danger">Delete workspace</Button>
        </DialogTrigger>
        <DialogContent>
          <DialogTitle>Delete {name}?</DialogTitle>
          <DialogDescription>This cannot be undone.</DialogDescription>
          <form onSubmit={(e) => void submit(e)} className="mt-4 space-y-3" noValidate autoComplete="off">
            <Field label="Type the workspace name" value={typed} error={err?.fieldMessage("confirmName")} hint={name} onChange={(e) => setTyped(e.target.value)} />
            <FormError error={err} fields={["confirmName"]} />
            <DialogFooter>
              <DialogClose asChild>
                <Button type="button">Cancel</Button>
              </DialogClose>
              <Button type="submit" variant="danger" disabled={busy || typed !== name}>
                {busy ? "Deleting…" : "Delete this workspace"}
              </Button>
            </DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </section>
  );
}
