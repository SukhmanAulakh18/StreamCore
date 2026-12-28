import { useInfiniteQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { Link, useNavigate } from "react-router";
import { api, ApiError } from "@/api/client";
import type { Role } from "@/api/types";
import { Confirm } from "@/components/Confirm";
import { errorMessage } from "@/components/form";
import { EmptyState, ErrorState, Loading, PageHeader, Status } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Select } from "@/components/ui/select";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtTime } from "@/lib/utils";
import { atLeast, grantableRoles, useMe, useRole, useWs } from "@/lib/workspace";

export function MembersPage() {
  const ws = useWs();
  const role = useRole();
  const me = useMe();
  const qc = useQueryClient();
  const navigate = useNavigate();
  const [notice, setNotice] = useState<string | null>(null);
  const [done, setDone] = useState("");
  const canManage = role === undefined ? true : atLeast(role, "admin");
  const isOwner = role === "owner";
  const q = useInfiniteQuery({
    queryKey: ["members", ws],
    queryFn: ({ pageParam, signal }) => api.listMembers(ws, pageParam ? { cursor: pageParam } : {}, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];

  const explain = (e: unknown) =>
    e instanceof ApiError && e.status === 409
      ? "A workspace needs at least one owner. Make someone else an owner first."
      : errorMessage(e);

  const changeRole = async (userId: string, r: Role) => {
    setNotice(null);
    try {
      await api.updateMember(ws, userId, r);
    } catch (e) {
      setNotice(explain(e));
    }
    await qc.invalidateQueries({ queryKey: ["members", ws] });
    if (userId === me.data?.user.id) await qc.invalidateQueries({ queryKey: ["me"] });
  };

  const options = (current: Role) => {
    const roles = grantableRoles(isOwner ? "owner" : "admin");
    return (roles.includes(current) ? roles : [...roles, current]).map((r) => ({ value: r, label: r }));
  };

  return (
    <div>
      <PageHeader title="Members" sub="People with access to this workspace." />
      {notice ? (
        <p role="alert" className="mb-3 rounded-md border border-danger/40 bg-danger-soft px-3 py-2 text-sm text-danger">
          {notice}
        </p>
      ) : null}
      <Status className="mb-3">{done}</Status>
      {q.isPending ? (
        <Loading label="Loading members" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title="No members" />
      ) : (
        <>
          <Table stack>
            <THead>
              <TR>
                <TH>Name</TH>
                <TH>Email</TH>
                <TH>Role</TH>
                <TH>Joined</TH>
                <TH>
                  <span className="sr-only">Actions</span>
                </TH>
              </TR>
            </THead>
            <TBody>
              {items.map((m) => {
                const self = m.user.id === me.data?.user.id;
                // Only an owner may change or remove an owner (the server enforces it too).
                const locked = m.role === "owner" && !isOwner;
                return (
                  <TR key={m.user.id}>
                    <TD className="font-medium">
                      {m.user.displayName}
                      {self ? <span className="ml-2 text-xs font-normal text-muted">(you)</span> : null}
                    </TD>
                    <TD data-label="Email" className="text-muted">{m.user.email}</TD>
                    <TD data-label="Role">
                      {canManage && !locked ? (
                        <Select label={`Role of ${m.user.displayName}`} value={m.role} options={options(m.role)} onValueChange={(r) => void changeRole(m.user.id, r as Role)} />
                      ) : (
                        <Badge tone={m.role === "owner" ? "accent" : "neutral"}>{m.role}</Badge>
                      )}
                    </TD>
                    <TD data-label="Joined" className="num whitespace-nowrap text-muted">{fmtTime(m.joinedAt)}</TD>
                    <TD className="text-right whitespace-nowrap">
                      {canManage && !locked ? (
                        <Confirm
                          label={self ? "Leave" : "Remove"}
                          ariaLabel={`${self ? "Leave workspace as" : "Remove"} ${m.user.displayName}`}
                          title={self ? "Leave workspace?" : "Remove member?"}
                          description={
                            self ? (
                              "You will lose access to this workspace and the API keys you created in it are revoked."
                            ) : (
                              <>
                                <strong>{m.user.displayName}</strong> loses access, and the API keys they created in this workspace are revoked.
                              </>
                            )
                          }
                          confirmLabel={self ? "Leave" : "Remove"}
                          onConfirm={async () => {
                            try {
                              await api.removeMember(ws, m.user.id);
                            } catch (e) {
                              if (e instanceof ApiError && e.status === 409) throw new ApiError({ status: 409, title: "Cannot remove the last owner", detail: "A workspace needs at least one owner. Make someone else an owner first." });
                              throw e;
                            }
                            if (self) {
                              // This workspace is gone for this account: leave it before its pages say "not found".
                              const name = me.data?.workspaces.find((x) => x.workspace.slug === ws)?.workspace.name ?? ws;
                              navigate("/", { replace: true, state: { notice: `You left ${name}.` } });
                              await qc.invalidateQueries({ queryKey: ["me"] });
                              return;
                            }
                            setDone(`${m.user.displayName} was removed from this workspace.`);
                            await qc.invalidateQueries({ queryKey: ["members", ws] });
                          }}
                        />
                      ) : null}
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
      <p className="mt-6 text-sm text-muted">
        Guardrails, webhooks and provisioning are in{" "}
        <Link to={`/w/${encodeURIComponent(ws)}/settings`} className="text-accent underline">
          Settings
        </Link>
        .
      </p>
    </div>
  );
}
