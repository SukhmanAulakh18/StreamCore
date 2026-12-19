import { useInfiniteQuery } from "@tanstack/react-query";
import { Link, useParams } from "react-router";
import { useWs } from "@/lib/workspace";
import { api } from "@/api/client";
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
  return (
    <div>
      <Table>
        <THead>
          <TR>
            <TH>Group</TH>
            <TH>State</TH>
            <TH className="text-right">Members</TH>
            <TH className="text-right">Total lag</TH>
          </TR>
        </THead>
        <TBody>
          {items.map((g) => (
            <TR key={g.groupId}>
              <TD className="font-mono">
                <Link to={`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(clusterId)}/groups/${encodeURIComponent(g.groupId)}`} className="text-accent underline-offset-2 hover:underline">
                  {g.groupId}
                </Link>
              </TD>
              <TD>
                <Badge tone={stateTone(g.state)}>{g.state}</Badge>
              </TD>
              <TD className="num text-right">{fmtInt(g.members)}</TD>
              <TD className="num text-right">{fmtInt(g.totalLag)}</TD>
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
