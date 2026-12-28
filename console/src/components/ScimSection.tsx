import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { api } from "@/api/client";
import type { ApiKeyRole, ScimTokenCreated } from "@/api/types";
import { Confirm } from "@/components/Confirm";
import { errorMessage } from "@/components/form";
import { ShowOnce } from "@/components/ShowOnce";
import { ErrorState, Loading, Status } from "@/components/states";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogTitle } from "@/components/ui/dialog";
import { Select } from "@/components/ui/select";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtTime } from "@/lib/utils";
import { useRole, useWs } from "@/lib/workspace";

const NONE = "none";
const ROLE_OPTIONS = [
  { value: NONE, label: "no role" },
  { value: "viewer", label: "viewer" },
  { value: "operator", label: "operator" },
  { value: "admin", label: "admin" },
];

/** SCIM 2.0 provisioning (ADR-0029). Admins map groups to roles; only an owner manages the token. */
export function ScimSection() {
  const ws = useWs();
  const isOwner = useRole() === "owner";
  const qc = useQueryClient();
  const [notice, setNotice] = useState<string | null>(null);
  const [done, setDone] = useState("");
  // The token lives only in this state; closing the dialog drops it.
  const [created, setCreated] = useState<ScimTokenCreated | null>(null);
  const tokens = useQuery({ queryKey: ["scim-tokens", ws], queryFn: ({ signal }) => api.listScimTokens(ws, signal) });
  const groups = useQuery({ queryKey: ["scim-groups", ws], queryFn: ({ signal }) => api.listScimGroupRoles(ws, signal) });
  const providers = useQuery({ queryKey: ["sso-providers"], queryFn: ({ signal }) => api.listSsoProviders(signal), retry: false });
  const active = tokens.data?.items.find((t) => !t.revokedAt);

  const create = async () => {
    setNotice(null);
    try {
      setCreated(await api.createScimToken(ws));
    } catch (e) {
      setNotice(errorMessage(e));
    }
    await qc.invalidateQueries({ queryKey: ["scim-tokens", ws] });
  };

  const map = async (groupId: string, role: string) => {
    setNotice(null);
    try {
      await api.setScimGroupRole(ws, groupId, role === NONE ? null : (role as ApiKeyRole));
    } catch (e) {
      setNotice(errorMessage(e));
    }
    await qc.invalidateQueries({ queryKey: ["scim-groups", ws] });
    await qc.invalidateQueries({ queryKey: ["members", ws] });
  };

  return (
    <section className="mt-10" aria-label="Provisioning (SCIM)">
      <h2 className="mb-1 text-base font-semibold">Provisioning (SCIM)</h2>
      <p className="mb-3 text-sm text-muted">Your identity provider adds and removes the members of this workspace, and maps groups to roles.</p>
      {providers.data && providers.data.items.length === 0 ? (
        <p role="status" className="mb-3 rounded-md border border-warn/40 bg-warn-soft px-3 py-2 text-sm text-warn">
          No single sign-on provider is configured. Users created by SCIM have no password, so they cannot sign in.
        </p>
      ) : null}
      {notice ? (
        <p role="alert" className="mb-3 rounded-md border border-danger/40 bg-danger-soft px-3 py-2 text-sm text-danger">
          {notice}
        </p>
      ) : null}
      <p className="mb-3 text-sm">
        SCIM base URL <code className="num break-all">{`${window.location.origin}/scim/v2`}</code>
      </p>
      <Status className="mb-3">{done}</Status>
      {tokens.isPending ? (
        <Loading label="Loading SCIM token" />
      ) : tokens.isError ? (
        <ErrorState error={tokens.error} onRetry={() => void tokens.refetch()} />
      ) : active ? (
        <div className="flex flex-wrap items-center gap-3 text-sm">
          <span>
            Token <span className="num">{active.prefix}</span>, created {fmtTime(active.createdAt)}, last used {active.lastUsedAt ? fmtTime(active.lastUsedAt) : "never"}
          </span>
          {isOwner ? (
            <Confirm
              label="Revoke"
              ariaLabel="Revoke SCIM token"
              title="Revoke SCIM token?"
              description="Your identity provider can no longer add, change or remove members. Existing members keep their access."
              confirmLabel="Revoke"
              onConfirm={async () => {
                await api.revokeScimToken(ws, active.id);
                setDone("SCIM token revoked.");
                await qc.invalidateQueries({ queryKey: ["scim-tokens", ws] });
              }}
            />
          ) : null}
        </div>
      ) : isOwner ? (
        <Button variant="primary" onClick={() => void create()}>
          Create SCIM token
        </Button>
      ) : (
        <p className="text-sm text-muted">No SCIM token. Only an owner can create one.</p>
      )}
      <Dialog open={created !== null} onOpenChange={(open) => (open ? null : setCreated(null))}>
        <DialogContent>
          <DialogTitle>SCIM token created</DialogTitle>
          <DialogDescription>Paste it into your identity provider together with the base URL.</DialogDescription>
          {created ? <ShowOnce label="SCIM token" value={created.token} warning="Copy it now. You will not see it again. Anyone who has it can add and remove members." /> : null}
          <DialogFooter>
            <Button variant="primary" onClick={() => setCreated(null)}>
              Done
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
      <h3 className="mt-6 mb-2 text-sm font-semibold">Groups</h3>
      {groups.isPending ? (
        <Loading label="Loading groups" />
      ) : groups.isError ? (
        <ErrorState error={groups.error} onRetry={() => void groups.refetch()} />
      ) : groups.data.items.length === 0 ? (
        <p className="text-sm text-muted">No groups yet. They appear when your identity provider pushes them.</p>
      ) : (
        <Table stack>
          <THead>
            <TR>
              <TH>Group</TH>
              <TH>Members</TH>
              <TH>Role</TH>
            </TR>
          </THead>
          <TBody>
            {groups.data.items.map((g) => (
              <TR key={g.groupId}>
                <TD className="font-medium">{g.displayName}</TD>
                <TD data-label="Members" className="num text-muted">{g.members}</TD>
                <TD data-label="Role">
                  <Select label={`Role of group ${g.displayName}`} value={g.role ?? NONE} options={ROLE_OPTIONS} onValueChange={(r) => void map(g.groupId, r)} />
                </TD>
              </TR>
            ))}
          </TBody>
        </Table>
      )}
      <p className="mt-2 text-sm text-muted">A provisioned member gets the highest role of their groups, or viewer. Owners are never changed.</p>
    </section>
  );
}
