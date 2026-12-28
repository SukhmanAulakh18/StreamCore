import { useInfiniteQuery, useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api, ApiError } from "@/api/client";
import type { ApiKeyCreated, ApiKeyRole } from "@/api/types";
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

function CreateKeyForm({ onCreated, onClose }: { onCreated: () => void; onClose: () => void }) {
  const ws = useWs();
  const caller = useRole() ?? "admin";
  const [name, setName] = useState("");
  const [role, setRole] = useState<ApiKeyRole>("viewer");
  const [days, setDays] = useState("90");
  // The full key lives only in this component's state; closing the dialog unmounts it.
  const [created, setCreated] = useState<ApiKeyCreated | null>(null);
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [busy, setBusy] = useState(false);

  const daysNum = days.trim() === "" ? null : Number(days);
  const daysBad = daysNum !== null && (!Number.isInteger(daysNum) || daysNum < 1 || daysNum > 365);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      const c = await api.createApiKey(ws, { name: name.trim(), role, expiresInDays: daysNum });
      setCreated(c);
      onCreated();
    } catch (e2) {
      setErr(toApiError(e2));
    } finally {
      setBusy(false);
    }
  };

  if (created) {
    return (
      <div className="space-y-4">
        <DialogTitle>API key created</DialogTitle>
        <DialogDescription>
          Use it as a bearer token for <strong>{created.name}</strong> ({created.role}).
        </DialogDescription>
        <ShowOnce label="API key" value={created.key} warning="Copy it now. You won't see this key again. Keep it secret; if it leaks, revoke it." />
        <DialogFooter>
          <Button variant="primary" onClick={onClose}>
            Done
          </Button>
        </DialogFooter>
      </div>
    );
  }
  const roles = grantableRoles(caller, "admin") as ApiKeyRole[];
  return (
    <form onSubmit={(e) => void submit(e)} className="space-y-4" noValidate>
      <DialogTitle>Create API key</DialogTitle>
      <DialogDescription>For scripts and CI. A key never has more access than your own role, and is never an owner.</DialogDescription>
      <Field label="Name" required autoFocus maxLength={100} value={name} error={err?.fieldMessage("name")} onChange={(e) => setName(e.target.value)} />
      <div>
        <label htmlFor="key-role" className="mb-1 block text-sm font-medium">
          Role
        </label>
        <Select id="key-role" label="Role" value={role} options={roles.map((r) => ({ value: r, label: r }))} onValueChange={(v) => setRole(v as ApiKeyRole)} />
      </div>
      <Field
        label="Expires in (days)"
        type="number"
        inputMode="numeric"
        min={1}
        max={365}
        value={days}
        placeholder="No expiry"
        error={daysBad ? "Enter a whole number from 1 to 365, or leave empty for no expiry." : err?.fieldMessage("expiresInDays")}
        hint="Leave empty for a key that does not expire."
        onChange={(e) => setDays(e.target.value)}
      />
      <FormError error={err} fields={["name", "expiresInDays"]} />
      <DialogFooter>
        <DialogClose asChild>
          <Button type="button">Cancel</Button>
        </DialogClose>
        <Button type="submit" variant="primary" disabled={busy || !name.trim() || daysBad}>
          {busy ? "Creating…" : "Create key"}
        </Button>
      </DialogFooter>
    </form>
  );
}

function CreateKeyDialog({ onCreated }: { onCreated: () => void }) {
  const [open, setOpen] = useState(false);
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <Button variant="primary">Create API key</Button>
      </DialogTrigger>
      <DialogContent>
        <CreateKeyForm onCreated={onCreated} onClose={() => setOpen(false)} />
      </DialogContent>
    </Dialog>
  );
}

export function ApiKeysPage() {
  const ws = useWs();
  const qc = useQueryClient();
  const can = useCan("admin");
  const q = useInfiniteQuery({
    queryKey: ["api-keys", ws],
    queryFn: ({ pageParam, signal }) => api.listApiKeys(ws, pageParam ? { cursor: pageParam } : {}, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
    enabled: can,
  });
  const refresh = () => qc.invalidateQueries({ queryKey: ["api-keys", ws] });
  const [done, setDone] = useState("");
  if (!can) return <ErrorState error={new ApiError({ status: 403, title: "Not allowed" })} />;
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  const now = Date.now();
  return (
    <div>
      <PageHeader title="API keys" sub="Machine access to this workspace. The secret is shown once, when the key is created.">
        <CreateKeyDialog onCreated={() => void refresh()} />
      </PageHeader>
      <Status className="mb-3">{done}</Status>
      {q.isPending ? (
        <Loading label="Loading API keys" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title="No API keys">Create one to call the API from scripts.</EmptyState>
      ) : (
        <>
          <Table stack>
            <THead>
              <TR>
                <TH>Name</TH>
                <TH>Prefix</TH>
                <TH>Role</TH>
                <TH>Created by</TH>
                <TH>Created</TH>
                <TH>Expires</TH>
                <TH>Last used</TH>
                <TH>
                  <span className="sr-only">Actions</span>
                </TH>
              </TR>
            </THead>
            <TBody>
              {items.map((k) => {
                const expired = k.expiresAt !== null && Date.parse(k.expiresAt) < now;
                return (
                  <TR key={k.id}>
                    <TD className="font-medium">
                      {k.name} {k.revokedAt ? <Badge tone="danger">revoked</Badge> : expired ? <Badge tone="warn">expired</Badge> : null}
                    </TD>
                    <TD data-label="Prefix" className="num text-muted">{k.prefix}</TD>
                    <TD data-label="Role">
                      <Badge>{k.role}</Badge>
                    </TD>
                    <TD data-label="Created by">{k.createdBy.displayName}</TD>
                    <TD data-label="Created" className="num whitespace-nowrap text-muted">{fmtTime(k.createdAt)}</TD>
                    <TD data-label="Expires" className="num whitespace-nowrap text-muted">{k.expiresAt ? fmtTime(k.expiresAt) : "never"}</TD>
                    <TD data-label="Last used" className="num whitespace-nowrap text-muted">{k.lastUsedAt ? fmtTime(k.lastUsedAt) : "never"}</TD>
                    <TD className="text-right">
                      {k.revokedAt ? null : (
                        <Confirm
                          label="Revoke"
                          ariaLabel={`Revoke ${k.name}`}
                          title="Revoke API key?"
                          description={
                            <>
                              <strong>{k.name}</strong> stops working on its next request. This cannot be undone.
                            </>
                          }
                          confirmLabel="Revoke"
                          onConfirm={async () => {
                            await api.revokeApiKey(ws, k.id);
                            setDone(`API key ${k.name} revoked.`);
                            await refresh();
                          }}
                        />
                      )}
                    </TD>
                  </TR>
                );
              })}
            </TBody>
          </Table>
          {q.hasNextPage ? (
            <div className="mt-3">
              <Button disabled={q.isFetchingNextPage} onClick={() => void q.fetchNextPage()}>
                {q.isFetchingNextPage ? "Loading…" : "Load more"}
              </Button>
            </div>
          ) : null}
        </>
      )}
    </div>
  );
}
