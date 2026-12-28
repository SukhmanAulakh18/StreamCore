import { useInfiniteQuery, useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api } from "@/api/client";
import type { AccessTokenCreated, ApiKeyRole, Membership } from "@/api/types";
import { Confirm } from "@/components/Confirm";
import { Field, FormError, toApiError } from "@/components/form";
import { ShowOnce } from "@/components/ShowOnce";
import { EmptyState, ErrorState, Loading, isSignInRefusal, Status } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Select } from "@/components/ui/select";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtTime } from "@/lib/utils";
import { grantableRoles } from "@/lib/workspace";

/** The client config for the control plane's MCP endpoint (docs/mcp). */
function assistantConfig(token: string) {
  const server = { type: "http", url: `${window.location.origin}/mcp`, headers: { Authorization: `Bearer ${token}` } };
  return JSON.stringify({ mcpServers: { streamcore: server } }, null, 2);
}

function CreateTokenForm({ ws, membership, onCreated, onClose }: { ws: string; membership: Membership; onCreated: () => void; onClose: () => void }) {
  const [name, setName] = useState("");
  const [role, setRole] = useState<ApiKeyRole>("viewer");
  const [days, setDays] = useState("30");
  // The token lives only in this component's state; closing the dialog unmounts it.
  const [created, setCreated] = useState<AccessTokenCreated | null>(null);
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [busy, setBusy] = useState(false);

  const daysNum = Number(days);
  const daysBad = !Number.isInteger(daysNum) || daysNum < 1 || daysNum > 365;

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      setCreated(await api.createAccessToken(ws, { name: name.trim(), role, expiresInDays: daysNum }));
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
        <DialogTitle>Access token created</DialogTitle>
        <DialogDescription>
          <strong>{created.name}</strong> ({created.role}) works on this workspace until {fmtTime(created.expiresAt)}.
        </DialogDescription>
        <ShowOnce label="Access token" value={created.token} warning="Copy it now. You will not see it again. Keep it secret; if it leaks, revoke it." />
        <ShowOnce
          label="Use with an AI assistant"
          value={assistantConfig(created.token)}
          rows={11}
          copyLabel="Copy config"
          warning="The token's role limits what the assistant can read."
        />
        <DialogFooter>
          <Button variant="primary" onClick={onClose}>
            Done
          </Button>
        </DialogFooter>
      </div>
    );
  }
  const roles = grantableRoles(membership.role, "admin") as ApiKeyRole[];
  return (
    <form onSubmit={(e) => void submit(e)} className="space-y-4" noValidate>
      <DialogTitle>Create access token</DialogTitle>
      <DialogDescription>For the CLI and your own scripts. A token acts as you, in one workspace, and never has more access than you.</DialogDescription>
      <Field label="Name" required autoFocus maxLength={64} value={name} error={err?.fieldMessage("name")} onChange={(e) => setName(e.target.value)} />
      <div>
        <label htmlFor="token-role" className="mb-1 block text-sm font-medium">
          Role
        </label>
        <Select id="token-role" label="Role" value={role} options={roles.map((r) => ({ value: r, label: r }))} onValueChange={(v) => setRole(v as ApiKeyRole)} />
      </div>
      <Field
        label="Expires in (days)"
        type="number"
        inputMode="numeric"
        required
        min={1}
        max={365}
        value={days}
        error={daysBad ? "Enter a whole number from 1 to 365." : err?.fieldMessage("expiresInDays")}
        onChange={(e) => setDays(e.target.value)}
      />
      <FormError error={err} fields={["name", "expiresInDays"]} />
      <DialogFooter>
        <DialogClose asChild>
          <Button type="button">Cancel</Button>
        </DialogClose>
        <Button type="submit" variant="primary" disabled={busy || !name.trim() || daysBad}>
          {busy ? "Creating…" : "Create token"}
        </Button>
      </DialogFooter>
    </form>
  );
}

function CreateTokenDialog({ ws, membership, onCreated }: { ws: string; membership: Membership; onCreated: () => void }) {
  const [open, setOpen] = useState(false);
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <Button variant="primary">Create token</Button>
      </DialogTrigger>
      <DialogContent className="max-h-[calc(100dvh-2rem)] overflow-y-auto">
        <CreateTokenForm ws={ws} membership={membership} onCreated={onCreated} onClose={() => setOpen(false)} />
      </DialogContent>
    </Dialog>
  );
}

function TokenList({ membership }: { membership: Membership }) {
  const ws = membership.workspace.slug;
  const qc = useQueryClient();
  const q = useInfiniteQuery({
    queryKey: ["access-tokens", ws],
    queryFn: ({ pageParam, signal }) => api.listAccessTokens(ws, pageParam ? { cursor: pageParam } : {}, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
  const refresh = () => qc.invalidateQueries({ queryKey: ["access-tokens", ws] });
  const [done, setDone] = useState("");
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  const now = Date.now();
  // Refused because of how you signed in: this page does not need the workspace, so no error block, only the reason.
  if (q.isError && isSignInRefusal(q.error)) {
    return (
      <p role="status" className="text-sm text-muted">
        Tokens for this workspace are not available in this session. {q.error.detail}
      </p>
    );
  }
  return (
    <div className="space-y-3">
      <CreateTokenDialog ws={ws} membership={membership} onCreated={() => void refresh()} />
      <Status>{done}</Status>
      {q.isPending ? (
        <Loading label="Loading access tokens" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title="No access tokens">Create one to use the CLI.</EmptyState>
      ) : (
        <>
          <Table stack>
            <THead>
              <TR>
                <TH>Name</TH>
                <TH>Prefix</TH>
                <TH>Role</TH>
                <TH>Expires</TH>
                <TH>Last used</TH>
                <TH>
                  <span className="sr-only">Actions</span>
                </TH>
              </TR>
            </THead>
            <TBody>
              {items.map((t) => (
                <TR key={t.id}>
                  <TD className="font-medium">
                    {t.name}{" "}
                    {t.revokedAt ? <Badge tone="danger">revoked</Badge> : Date.parse(t.expiresAt) < now ? <Badge tone="warn">expired</Badge> : null}
                  </TD>
                  <TD data-label="Prefix" className="num text-muted">{t.prefix}</TD>
                  <TD data-label="Role">
                    <Badge>{t.role}</Badge>
                  </TD>
                  <TD data-label="Expires" className="num whitespace-nowrap text-muted">{fmtTime(t.expiresAt)}</TD>
                  <TD data-label="Last used" className="num whitespace-nowrap text-muted">{t.lastUsedAt ? fmtTime(t.lastUsedAt) : "never"}</TD>
                  <TD className="text-right">
                    {t.revokedAt ? null : (
                      <Confirm
                        label="Revoke"
                        ariaLabel={`Revoke ${t.name}`}
                        title="Revoke access token?"
                        description={
                          <>
                            <strong>{t.name}</strong> stops working on its next request. This cannot be undone.
                          </>
                        }
                        confirmLabel="Revoke"
                        onConfirm={async () => {
                          await api.revokeAccessToken(ws, t.id);
                            setDone(`Access token ${t.name} revoked.`);
                          await refresh();
                        }}
                      />
                    )}
                  </TD>
                </TR>
              ))}
            </TBody>
          </Table>
          {q.hasNextPage ? (
            <Button disabled={q.isFetchingNextPage} onClick={() => void q.fetchNextPage()}>
              {q.isFetchingNextPage ? "Loading…" : "Load more"}
            </Button>
          ) : null}
        </>
      )}
    </div>
  );
}

/** Personal access tokens on the account page. Tokens belong to one workspace, so the workspace is chosen first. */
export function AccessTokensSection({ workspaces }: { workspaces: Membership[] }) {
  const [slug, setSlug] = useState("");
  const membership = workspaces.find((m) => m.workspace.slug === slug) ?? workspaces[0];
  return (
    <section className="mt-10" aria-labelledby="access-tokens-heading">
      <h2 id="access-tokens-heading" className="mb-1 text-base font-semibold">
        Access tokens
      </h2>
      <p className="mb-3 text-sm text-muted">Personal tokens for the CLI and scripts. The token is shown once, when it is created.</p>
      {!membership ? (
        <EmptyState title="No workspace">Join a workspace to create a token.</EmptyState>
      ) : (
        <>
          {workspaces.length > 1 ? (
            <div className="mb-3 max-w-sm">
              <label htmlFor="token-workspace" className="mb-1 block text-sm font-medium">
                Workspace
              </label>
              <Select
                id="token-workspace"
                label="Workspace"
                value={membership.workspace.slug}
                options={workspaces.map((m) => ({ value: m.workspace.slug, label: m.workspace.name }))}
                onValueChange={setSlug}
              />
            </div>
          ) : null}
          <TokenList key={membership.workspace.slug} membership={membership} />
        </>
      )}
    </section>
  );
}
