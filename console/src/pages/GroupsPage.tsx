import { useInfiniteQuery } from "@tanstack/react-query";
import { Link, useParams } from "react-router";
import { useWs } from "@/lib/workspace";
import { api } from "@/api/client";
import { Bar } from "@/components/Bars";
import { EmptyState, ErrorState, Loading } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtInt } from "@/lib/utils";

export function stateTone(state: string): "ok" | "warn" | "neutral" {
  if (state === "STABLE") return "ok";
  if (state === "EMPTY" || state === "DEAD") return "neutral";
  return "warn";
}

export function GroupsPage() {
  const { clusterId = "" } = useParams();
  const ws = useWs();
  const q = useInfiniteQuery({
    queryKey: ["groups", ws, clusterId],
    queryFn: ({ pageParam, signal }) => api.listGroups(ws, clusterId, pageParam ? { cursor: pageParam } : {}, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  if (q.isPending) return <Loading label="Loading consumer groups" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  if (items.length === 0) return <EmptyState title="No consumer groups">Groups appear once a consumer with a group id has committed offsets.</EmptyState>;
  const maxLag = Math.max(0, ...items.map((g) => g.totalLag));
  return (
    <div>
      <Table>
        <THead>
          <TR>
            <TH>Group</TH>
            <TH>State</TH>
            <TH className="text-right">Members</TH>
            <TH className="w-64 text-right">Total lag</TH>
          </TR>
        </THead>
        <TBody>
          {items.map((g) => (
            <TR key={g.groupId}>
              <TD className="font-mono">
                <Link to={`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(clusterId)}/groups/${encodeURIComponent(g.groupId)}`} className="font-medium text-accent underline-offset-4 hover:underline">
                  {g.groupId}
                </Link>
              </TD>
              <TD>
                <Badge tone={stateTone(g.state)} dot>
                  {g.state}
                </Badge>
              </TD>
              <TD className="num text-right">{fmtInt(g.members)}</TD>
              <TD>
                <div className="flex items-center justify-end gap-3">
                  <Bar value={g.totalLag} max={maxLag} tone={g.totalLag > 0 && g.totalLag >= maxLag * 0.6 ? "warn" : "accent"} className="max-w-32" />
                  <span className={`num w-16 text-right ${g.totalLag > 0 ? "font-semibold" : "text-muted"}`}>{fmtInt(g.totalLag)}</span>
                </div>
              </TD>
            </TR>
          ))}
        </TBody>
      </Table>
      {q.hasNextPage ? (
        <div className="mt-3">
          <Button disabled={q.isFetchingNextPage} onClick={() => void q.fetchNextPage()}>
            {q.isFetchingNextPage ? "Loading…" : "Load more"}
          </Button>
        </div>
      ) : null}
    </div>
  );
}
