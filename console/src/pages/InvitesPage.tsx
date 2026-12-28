import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api, ApiError } from "@/api/client";
import type { InviteCreated, Role } from "@/api/types";
import { Confirm } from "@/components/Confirm";
import { Field, FormError, toApiError } from "@/components/form";
import { ShowOnce } from "@/components/ShowOnce";
import { EmptyState, ErrorState, Loading, PageHeader, Status } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Select } from "@/components/ui/select";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtTime } from "@/lib/utils";
import { grantableRoles, useCan, useRole, useWs } from "@/lib/workspace";

function CreateInviteForm({ onCreated, onClose }: { onCreated: () => void; onClose: () => void }) {
  const ws = useWs();
  const caller = useRole() ?? "admin";
  const [role, setRole] = useState<Role>("viewer");
  const [note, setNote] = useState("");
  const [created, setCreated] = useState<InviteCreated | null>(null);
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [busy, setBusy] = useState(false);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      const c = await api.createInvite(ws, { role, ...(note.trim() ? { note: note.trim() } : {}) });
      setCreated(c);
      onCreated();
    } catch (e2) {
      setErr(toApiError(e2));
    } finally {
      setBusy(false);
    }
  };

  if (created) {
    const url = new URL(created.url, window.location.origin).toString();
    return (
      <div className="space-y-4">
        <DialogTitle>Invite created</DialogTitle>
        <DialogDescription>
          Share this link with the person you are inviting. They join as <strong>{created.role}</strong>.
        </DialogDescription>
        <ShowOnce label="Invite link" value={url} warning="Copy it now. You won't see this link again; if you lose it, revoke the invite and create a new one." />
        <DialogFooter>
          <Button variant="primary" onClick={onClose}>
            Done
          </Button>
        </DialogFooter>
      </div>
    );
  }
  return (
    <form onSubmit={(e) => void submit(e)} className="space-y-4">
      <DialogTitle>Create invite</DialogTitle>
      <DialogDescription>A single-use link, valid for 7 days.</DialogDescription>
      <div>
        <label htmlFor="invite-role" className="mb-1 block text-sm font-medium">
          Role
        </label>
        <Select id="invite-role" label="Role" value={role} options={grantableRoles(caller).map((r) => ({ value: r, label: r }))} onValueChange={(v) => setRole(v as Role)} />
        {err?.fieldMessage("role") ? <p className="mt-1 text-sm text-danger">{err.fieldMessage("role")}</p> : null}
      </div>
      <Field label="Note (optional)" maxLength={200} value={note} error={err?.fieldMessage("note")} hint="For you only, for example who this is for. The invitee does not see it." onChange={(e) => setNote(e.target.value)} />
      <FormError error={err} fields={["role", "note"]} />
      <DialogFooter>
        <DialogClose asChild>
          <Button type="button">Cancel</Button>
        </DialogClose>
        <Button type="submit" variant="primary" disabled={busy}>
          {busy ? "Creating…" : "Create invite"}
        </Button>
      </DialogFooter>
    </form>
  );
}

function CreateInviteDialog({ onCreated }: { onCreated: () => void }) {
  const [open, setOpen] = useState(false);
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <Button variant="primary">Create invite</Button>
      </DialogTrigger>
      {/* The form (and the one-time link it holds) unmounts when the dialog closes. */}
      <DialogContent>
        <CreateInviteForm onCreated={onCreated} onClose={() => setOpen(false)} />
      </DialogContent>
    </Dialog>
  );
}

export function InvitesPage() {
  const ws = useWs();
  const qc = useQueryClient();
  const can = useCan("admin");
  const q = useQuery({ queryKey: ["invites", ws], queryFn: ({ signal }) => api.listInvites(ws, signal), enabled: can });
  const refresh = () => qc.invalidateQueries({ queryKey: ["invites", ws] });
  const [done, setDone] = useState("");
  if (!can) return <ErrorState error={new ApiError({ status: 403, title: "Not allowed" })} />;
  return (
    <div>
      <PageHeader title="Invites" sub="Open invite links. They can be used once.">
        <CreateInviteDialog onCreated={() => void refresh()} />
      </PageHeader>
      <Status className="mb-3">{done}</Status>
      {q.isPending ? (
        <Loading label="Loading invites" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : q.data.items.length === 0 ? (
        <EmptyState title="No open invites">Create an invite to add someone to this workspace.</EmptyState>
      ) : (
        <Table stack>
          <THead>
            <TR>
              <TH>Role</TH>
              <TH>Note</TH>
              <TH>Created by</TH>
              <TH>Expires</TH>
              <TH>
                <span className="sr-only">Actions</span>
              </TH>
            </TR>
          </THead>
          <TBody>
            {q.data.items.map((i) => (
              <TR key={i.id}>
                <TD data-label="Role">
                  <Badge tone={i.role === "owner" ? "accent" : "neutral"}>{i.role}</Badge>
                </TD>
                <TD data-label="Note" className="max-w-xs truncate text-muted">{i.note ?? "–"}</TD>
                <TD data-label="Created by">{i.createdBy.displayName}</TD>
                <TD data-label="Expires" className="num whitespace-nowrap text-muted">{fmtTime(i.expiresAt)}</TD>
                <TD className="text-right">
                  <Confirm
                    label="Revoke"
                    ariaLabel={`Revoke invite${i.note ? ` ${i.note}` : ""} (${i.role})`}
                    title="Revoke invite?"
                    description="The link stops working immediately."
                    confirmLabel="Revoke"
                    onConfirm={async () => {
                      await api.revokeInvite(ws, i.id);
                            setDone("Invite revoked. Its link no longer works.");
                      await refresh();
                    }}
                  />
                </TD>
              </TR>
            ))}
          </TBody>
        </Table>
      )}
    </div>
  );
}
