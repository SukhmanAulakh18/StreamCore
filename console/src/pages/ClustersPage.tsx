import { isLocalhost, LOCALHOST_HINT, unreachableMessage } from "@/lib/clusters";
import { useInfiniteQuery, useMutation, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { Link } from "react-router";
import { api, ApiError } from "@/api/client";
import type { Cluster, ConnectionTest } from "@/api/types";
import { IconCheck } from "@/components/icons";
import { EmptyState, ErrorState, Loading, PageHeader, Status } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { ClusterDialog, describeCredentials } from "@/components/ClusterDialog";
import { fmtTime } from "@/lib/utils";
import { useCan, useWs } from "@/lib/workspace";

function TestResult({ r, bootstrap }: { r: ConnectionTest | ApiError; bootstrap: string }) {
  if (r instanceof ApiError) {
    return (
      <span role="status" className="text-danger">
        Failed: {r.title}
      </span>
    );
  }
  if (!r.ok) {
    // Authentication failing proves the cluster was reached.
    const auth = r.error === "Authentication failed.";
    return (
      <div role="status" className="w-64 max-w-full text-danger">
        {auth ? r.error : unreachableMessage(bootstrap)}
        {!auth && isLocalhost(bootstrap) ? <span className="mt-1 block">{LOCALHOST_HINT}</span> : null}
        <details className="mt-1 text-xs text-muted">
          <summary className="cursor-pointer">Technical detail</summary>
          {r.error} <span className="num">({r.latencyMs} ms)</span>
        </details>
      </div>
    );
  }
  return (
    <span role="status" className="inline-flex items-center gap-1.5 whitespace-nowrap text-ok">
      <IconCheck className="size-3.5" aria-hidden />
      OK <span className="num">{r.latencyMs} ms</span>, <span className="num">{r.brokerCount ?? "?"}</span> {r.brokerCount === 1 ? "broker" : "brokers"}
    </span>
  );
}

function DeleteDialog({ cluster, onDeleted }: { cluster: Cluster; onDeleted: (name: string) => void }) {
  const ws = useWs();
  const qc = useQueryClient();
  const [open, setOpen] = useState(false);
  const del = useMutation({
    mutationFn: () => api.deleteCluster(ws, cluster.id),
    onSuccess: async () => {
      setOpen(false);
      onDeleted(cluster.name);
      await qc.invalidateQueries({ queryKey: ["clusters"] });
    },
  });
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <Button size="sm" variant="ghost" aria-label={`Delete ${cluster.name}`}>
          Delete
        </Button>
      </DialogTrigger>
      <DialogContent>
        <DialogTitle>Delete cluster?</DialogTitle>
        <DialogDescription>
          Forget <strong>{cluster.name}</strong> in StreamCore. The Kafka cluster itself is not touched.
          Planned or approved replays from or into it are cancelled, and it cannot be deleted while one is running. Pending offset resets on it are cancelled too.
        </DialogDescription>
        {del.isError ? (
          <p role="alert" className="mt-3 text-sm text-danger">
            {del.error.message}
          </p>
        ) : null}
        <DialogFooter>
          <DialogClose asChild>
            <Button>Cancel</Button>
          </DialogClose>
          <Button variant="danger" disabled={del.isPending} onClick={() => del.mutate()}>
            {del.isPending ? "Deleting…" : "Delete"}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function ClusterRow({ cluster, onDeleted }: { cluster: Cluster; onDeleted: (name: string) => void }) {
  const ws = useWs();
  const admin = useCan("admin");
  const [result, setResult] = useState<ConnectionTest | ApiError | null>(null);
  const test = useMutation({
    mutationFn: () => api.testConnection(ws, cluster.id),
    onSuccess: setResult,
    onError: (e) => setResult(e instanceof ApiError ? e : new ApiError({ status: 0, title: "Request failed" })),
  });
  return (
    <TR>
      <TD className="font-medium whitespace-nowrap">
        <Link to={`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(cluster.id)}/topics`} className="font-semibold text-fg underline-offset-4 hover:text-accent hover:underline">
          {cluster.name}
        </Link>
        {cluster.isSandbox ? (
          <Badge tone="sandbox" dot className="ml-2">
            Sandbox
          </Badge>
        ) : (
          <Badge tone="danger" dot className="ml-2">
            Production
          </Badge>
        )}
      </TD>
      <TD data-label="Bootstrap servers" className="max-w-48 font-mono text-xs break-all text-muted">{cluster.bootstrapServers}</TD>
      <TD data-label="Security">
        <Badge>{cluster.securityProtocol}</Badge>
        {cluster.credentialSummary ? <span className="mt-1 block max-w-52 text-xs leading-snug text-muted">{describeCredentials(cluster.credentialSummary)}</span> : null}
      </TD>
      <TD data-label="Created" className="num text-[0.8rem] whitespace-nowrap text-muted">{fmtTime(cluster.createdAt)}</TD>
      <TD data-label={test.isPending || result ? "Connection" : undefined}>{test.isPending ? <span role="status" className="text-muted">Testing…</span> : result ? <TestResult r={result} bootstrap={cluster.bootstrapServers} /> : null}</TD>
      <TD className="text-right">
        <div className="flex justify-end gap-1">
          <Button size="sm" disabled={test.isPending} onClick={() => test.mutate()} aria-label={`Test connection for ${cluster.name}`}>
            Test connection
          </Button>
          {admin ? (
            <>
              <ClusterDialog
                cluster={cluster}
                trigger={
                  <Button size="sm" variant="ghost" aria-label={`Edit ${cluster.name}`}>
                    Edit
                  </Button>
                }
              />
              <DeleteDialog cluster={cluster} onDeleted={onDeleted} />
            </>
          ) : null}
        </div>
      </TD>
    </TR>
  );
}

export function ClustersPage() {
  const ws = useWs();
  const admin = useCan("admin");
  const [done, setDone] = useState("");
  const q = useInfiniteQuery({
    queryKey: ["clusters", ws],
    queryFn: ({ pageParam, signal }) => api.listClusters(ws, pageParam ? { cursor: pageParam } : {}, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  return (
    <div>
      <PageHeader title="Clusters" sub="Kafka clusters registered in this workspace. StreamCore can write to one when asked: replays, offset resets, new topics (operators on a sandbox, admins elsewhere) and Lab experiments, which run on sandboxes only.">
        {admin ? <ClusterDialog trigger={<Button variant="primary">Register cluster</Button>} /> : null}
      </PageHeader>
      <Status className="mb-3">{done}</Status>
      {q.isPending ? (
        <Loading label="Loading clusters" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title="No clusters registered yet">
          <p>
            With Docker Compose, choose Register cluster and enter <code className="num">kafka:9092</code>, the Kafka service of the stack. A control plane running directly on your machine reaches that same broker at <code className="num">localhost:9094</code>.
          </p>
        </EmptyState>
      ) : (
        <>
          <Table stack>
            <THead>
              <TR>
                <TH>Name</TH>
                <TH>Bootstrap servers</TH>
                <TH>Security</TH>
                <TH>Created</TH>
                <TH>Connection</TH>
                <TH>
                  <span className="sr-only">Actions</span>
                </TH>
              </TR>
            </THead>
            <TBody>
              {items.map((c) => (
                <ClusterRow key={c.id} cluster={c} onDeleted={(name) => setDone(`Cluster ${name} deleted. Kafka was not changed.`)} />
              ))}
            </TBody>
          </Table>
          {q.hasNextPage ? (
            <div className="mt-3">
              <Button disabled={q.isFetchingNextPage} onClick={() => void q.fetchNextPage()}>
                {q.isFetchingNextPage ? "Loading…" : "Load more"}
              </Button>
            </div>
          ) : (
            <p className="mt-3 text-sm text-muted">
              <Badge>{items.length}</Badge> {items.length === 1 ? "cluster" : "clusters"}
            </p>
          )}
        </>
      )}
    </div>
  );
}
