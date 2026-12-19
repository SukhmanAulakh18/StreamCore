import { useInfiniteQuery, useMutation } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api, ApiError } from "@/api/client";
import { errorMessage } from "@/components/form";
import { EmptyState, ErrorState, Loading, PageHeader } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtInt, fmtTime } from "@/lib/utils";
import { useCan, useWs } from "@/lib/workspace";

function Verify() {
  const ws = useWs();
  const m = useMutation({ mutationFn: () => api.verifyAuditChain(ws) });
  return (
    <div className="flex flex-wrap items-center gap-3">
      <Button disabled={m.isPending} onClick={() => m.mutate()}>
        {m.isPending ? "Verifying…" : "Verify chain"}
      </Button>
      <div role="status" aria-live="polite" className="text-sm">
        {m.data ? (
          m.data.ok ? (
            <span className="text-ok">
              Chain intact: <span className="num">{fmtInt(m.data.checked)}</span> events checked.
            </span>
          ) : (
            <span className="text-danger">
              Chain broken at event <span className="num">{m.data.firstBrokenId ?? "?"}</span> (<span className="num">{fmtInt(m.data.checked)}</span> events checked).
            </span>
          )
        ) : m.isError ? (
          <span className="text-danger">{errorMessage(m.error)}</span>
        ) : null}
      </div>
    </div>
  );
}

export function AuditPage() {
  const ws = useWs();
  const can = useCan("admin");
  const [draft, setDraft] = useState("");
  const [action, setAction] = useState("");
  const q = useInfiniteQuery({
    queryKey: ["audit", ws, action],
    queryFn: ({ pageParam, signal }) => api.listAuditEvents(ws, { action: action || undefined, cursor: pageParam || undefined }, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
    enabled: can,
  });
  if (!can) return <ErrorState error={new ApiError({ status: 403, title: "Not allowed" })} />;
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  const apply = (e: FormEvent) => {
    e.preventDefault();
    setAction(draft.trim());
  };
  return (
    <div>
      <PageHeader title="Audit log" sub="Newest first. Each event is chained to the one before it.">
        <Verify />
      </PageHeader>
      <form onSubmit={apply} className="mb-3 flex items-end gap-2" role="search">
        <div>
          <label htmlFor="audit-action" className="mb-1 block text-sm font-medium">
            Action
          </label>
          <Input id="audit-action" className="num w-64" placeholder="cluster.created" maxLength={64} value={draft} onChange={(e) => setDraft(e.target.value)} />
        </div>
        <Button type="submit">Filter</Button>
        {action ? (
          <Button
            type="button"
            variant="ghost"
            onClick={() => {
              setDraft("");
              setAction("");
            }}
          >
            Clear
          </Button>
        ) : null}
      </form>
      {q.isPending ? (
        <Loading label="Loading audit events" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title="No audit events">{action ? "Nothing matches this action." : "Actions in this workspace will appear here."}</EmptyState>
      ) : (
        <>
          <Table>
            <THead>
              <TR>
                <TH>Time</TH>
                <TH>Actor</TH>
                <TH>Action</TH>
                <TH>Target</TH>
                <TH>Details</TH>
              </TR>
            </THead>
            <TBody>
              {items.map((ev) => {
                const keys = Object.keys(ev.details ?? {});
                return (
                  <TR key={ev.id} className="align-top">
                    <TD className="num whitespace-nowrap text-muted">{fmtTime(ev.at)}</TD>
                    <TD>
                      <span className="break-all">{ev.actorLabel}</span> <Badge>{ev.actorType}</Badge>
                    </TD>
                    <TD className="num whitespace-nowrap">{ev.action}</TD>
                    <TD className="num break-all text-muted">{ev.target ?? "–"}</TD>
                    <TD>
                      {keys.length === 0 ? (
                        <span className="text-muted">–</span>
                      ) : (
                        // Server-provided JSON, rendered as text only.
                        <pre className="num max-w-md overflow-x-auto text-xs whitespace-pre-wrap break-all">{JSON.stringify(ev.details, null, 2)}</pre>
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
                {q.isFetchingNextPage ? "Loading…" : "Load older events"}
              </Button>
            </div>
          ) : null}
        </>
      )}
    </div>
  );
}
