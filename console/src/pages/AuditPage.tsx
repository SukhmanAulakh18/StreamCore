import { useInfiniteQuery, useMutation } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api, ApiError } from "@/api/client";
import type { AuditEvent } from "@/api/types";
import { errorMessage } from "@/components/form";
import { EmptyState, ErrorState, Loading, PageHeader } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { cn, fmtInt, fmtTime } from "@/lib/utils";
import { useCan, useWs } from "@/lib/workspace";

const short = (v: unknown): string => {
  const text = typeof v === "object" && v !== null ? JSON.stringify(v) : String(v);
  return text.length > 40 ? `${text.slice(0, 39)}…` : text;
};

/** One line of the plain values; a nested object is represented by its topic, if it has one. */
export function summarize(details: Record<string, unknown>): string {
  const parts = Object.entries(details).flatMap(([k, v]) => {
    if (v === null || v === undefined) return [];
    if (typeof v !== "object") return [`${k}: ${short(v)}`];
    const topic = (v as { topic?: unknown }).topic;
    return typeof topic === "string" ? [`${k}: ${short(topic)}`] : [];
  });
  return parts.slice(0, 3).join(" · ");
}

function Target({ event }: { event: AuditEvent }) {
  const { target, targetLabel } = event;
  if (!target) return <span className="text-muted">–</span>;
  if (!targetLabel) return <span className="num break-all">{target}</span>;
  const gone = targetLabel === "deleted" || targetLabel === "no longer a member";
  return (
    <span className={cn("break-all", gone && "text-muted italic")} title={target}>
      {targetLabel}
    </span>
  );
}

function Details({ event }: { event: AuditEvent }) {
  const details = event.details ?? {};
  const summary = summarize(details);
  if (Object.keys(details).length === 0 && !event.targetLabel) return <span className="text-muted">–</span>;
  return (
    <div className="max-w-md min-w-0">
      {summary ? <p className="break-all">{summary}</p> : null}
      <details>
        <summary className="cursor-pointer text-accent">Details</summary>
        {event.targetLabel ? <p className="num mt-1 text-xs break-all text-muted">Target id: {event.target}</p> : null}
        {/* Server-provided JSON, rendered as text only. */}
        <pre className="num mt-1 text-xs break-all whitespace-pre-wrap">{JSON.stringify(details, null, 2)}</pre>
      </details>
    </div>
  );
}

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
          <Input id="audit-action" className="num w-64" placeholder="replay or cluster.created" maxLength={64} value={draft} onChange={(e) => setDraft(e.target.value)} />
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
          <Table stack>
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
              {items.map((ev) => (
                <TR key={ev.id} className="align-top">
                  <TD data-label="Time" className="num whitespace-nowrap text-muted">{fmtTime(ev.at)}</TD>
                  <TD data-label="Actor">
                    <span className="break-all">{ev.actorLabel}</span> <Badge>{ev.actorType}</Badge>
                  </TD>
                  <TD data-label="Action" className="num whitespace-nowrap">{ev.action}</TD>
                  <TD data-label="Target">
                    <Target event={ev} />
                  </TD>
                  <TD data-label="Details">
                    <Details event={ev} />
                  </TD>
                </TR>
              ))}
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
