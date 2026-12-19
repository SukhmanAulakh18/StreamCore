import { useInfiniteQuery, useMutation, useQueryClient } from "@tanstack/react-query";
import { useId, useState, type FormEvent } from "react";
import { Link } from "react-router";
import { api, ApiError } from "@/api/client";
import type { Cluster, ConnectionTest } from "@/api/types";
import { EmptyState, ErrorState, Loading, PageHeader } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtTime } from "@/lib/utils";

function RegisterDialog() {
  const qc = useQueryClient();
  const [open, setOpen] = useState(false);
  const [name, setName] = useState("");
  const [servers, setServers] = useState("");
  const [err, setErr] = useState<ApiError | null>(null);
  const nameId = useId();
  const serversId = useId();

  const create = useMutation({
    mutationFn: () => api.createCluster({ name: name.trim(), bootstrapServers: servers.trim() }),
    onSuccess: async () => {
      await qc.invalidateQueries({ queryKey: ["clusters"] });
      setOpen(false);
      setName("");
      setServers("");
      setErr(null);
    },
    onError: (e) => setErr(e instanceof ApiError ? e : new ApiError({ status: 0, title: "Request failed" })),
  });

  // 409 is a name clash; 422 is the host allowlist; 400 carries per-field messages.
  const nameError = err ? err.fieldMessage("name") ?? (err.status === 409 ? err.detail ?? "A cluster with this name already exists." : undefined) : undefined;
  const serversError = err
    ? err.fieldMessage("bootstrapServers") ?? (err.status === 422 ? err.detail ?? "A bootstrap host is not allowed." : undefined)
    : undefined;
  const general = err && !nameError && !serversError ? err : null;

  const submit = (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    create.mutate();
  };

  return (
    <Dialog
      open={open}
      onOpenChange={(o) => {
        setOpen(o);
        if (!o) setErr(null);
      }}
    >
      <DialogTrigger asChild>
        <Button variant="primary">Register cluster</Button>
      </DialogTrigger>
      <DialogContent>
        <DialogTitle>Register cluster</DialogTitle>
        <DialogDescription>Registering saves the address only. It does not connect; use Test connection afterwards.</DialogDescription>
        <form onSubmit={submit} className="mt-4 space-y-4" noValidate>
          <div>
            <label htmlFor={nameId} className="mb-1 block text-sm font-medium">
              Name
            </label>
            <Input id={nameId} value={name} maxLength={100} required autoFocus onChange={(e) => setName(e.target.value)} aria-invalid={!!nameError} aria-describedby={nameError ? `${nameId}-e` : undefined} />
            {nameError ? (
              <p id={`${nameId}-e`} className="mt-1 text-sm text-danger">
                {nameError}
              </p>
            ) : null}
          </div>
          <div>
            <label htmlFor={serversId} className="mb-1 block text-sm font-medium">
              Bootstrap servers
            </label>
            <Input id={serversId} className="num" value={servers} maxLength={1000} required placeholder="localhost:9092" onChange={(e) => setServers(e.target.value)} aria-invalid={!!serversError} aria-describedby={`${serversId}-h`} />
            <p id={`${serversId}-h`} className={serversError ? "mt-1 text-sm text-danger" : "mt-1 text-sm text-muted"}>
              {serversError ?? "Comma-separated host:port list."}
            </p>
            {err?.status === 422 ? (
              <p className="mt-1 text-sm text-muted">
                Every host must be on the control plane&apos;s allowlist, which stops it being pointed at arbitrary internal addresses. Ask the operator to add the host, or use an allowed one such as <code className="num">localhost:9092</code>.
              </p>
            ) : null}
          </div>
          {general ? (
            <p role="alert" className="text-sm text-danger">
              {general.title}
              {general.detail ? `: ${general.detail}` : ""}
            </p>
          ) : null}
          <DialogFooter>
            <DialogClose asChild>
              <Button type="button">Cancel</Button>
            </DialogClose>
            <Button type="submit" variant="primary" disabled={create.isPending || !name.trim() || !servers.trim()}>
              {create.isPending ? "Registering…" : "Register"}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

function TestResult({ r }: { r: ConnectionTest | ApiError }) {
  if (r instanceof ApiError) {
    return (
      <span role="status" className="text-danger">
        Failed: {r.title}
      </span>
    );
  }
  if (!r.ok) {
    return (
      <span role="status" className="text-danger">
        Unreachable{r.error ? `: ${r.error}` : ""} <span className="num text-muted">({r.latencyMs} ms)</span>
      </span>
    );
  }
  return (
    <span role="status" className="whitespace-nowrap text-ok">
      OK <span className="num">{r.latencyMs} ms</span>, <span className="num">{r.brokerCount ?? "?"}</span> {r.brokerCount === 1 ? "broker" : "brokers"}
    </span>
  );
}

function DeleteDialog({ cluster }: { cluster: Cluster }) {
  const qc = useQueryClient();
  const [open, setOpen] = useState(false);
  const del = useMutation({
    mutationFn: () => api.deleteCluster(cluster.id),
    onSuccess: async () => {
      setOpen(false);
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

function ClusterRow({ cluster }: { cluster: Cluster }) {
  const [result, setResult] = useState<ConnectionTest | ApiError | null>(null);
  const test = useMutation({
    mutationFn: () => api.testConnection(cluster.id),
    onSuccess: setResult,
    onError: (e) => setResult(e instanceof ApiError ? e : new ApiError({ status: 0, title: "Request failed" })),
  });
  return (
    <TR>
      <TD className="font-medium whitespace-nowrap">
        <Link to={`/clusters/${encodeURIComponent(cluster.id)}/topics`} className="text-accent underline-offset-2 hover:underline">
          {cluster.name}
        </Link>
      </TD>
      <TD className="num">{cluster.bootstrapServers}</TD>
      <TD className="num whitespace-nowrap text-muted">{fmtTime(cluster.createdAt)}</TD>
      <TD>{test.isPending ? <span role="status" className="text-muted">Testing…</span> : result ? <TestResult r={result} /> : null}</TD>
      <TD className="whitespace-nowrap text-right">
        <Button size="sm" disabled={test.isPending} onClick={() => test.mutate()} aria-label={`Test connection for ${cluster.name}`}>
          Test connection
        </Button>{" "}
        <DeleteDialog cluster={cluster} />
      </TD>
    </TR>
  );
}

export function ClustersPage() {
  const q = useInfiniteQuery({
    queryKey: ["clusters"],
    queryFn: ({ pageParam, signal }) => api.listClusters(pageParam ? { cursor: pageParam } : {}, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  return (
    <div>
      <PageHeader title="Clusters" sub="Kafka clusters registered in this workspace. Access is read-only.">
        <RegisterDialog />
      </PageHeader>
      {q.isPending ? (
        <Loading label="Loading clusters" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title="No clusters registered yet">
          <p>
            To inspect the bundled local cluster, choose Register cluster and enter <code className="num">localhost:9092</code>. Inside Docker Compose use <code className="num">kafka:9092</code>.
          </p>
        </EmptyState>
      ) : (
        <>
          <Table>
            <THead>
              <TR>
                <TH>Name</TH>
                <TH>Bootstrap servers</TH>
                <TH>Created</TH>
                <TH>Connection</TH>
                <TH>
                  <span className="sr-only">Actions</span>
                </TH>
              </TR>
            </THead>
            <TBody>
              {items.map((c) => (
                <ClusterRow key={c.id} cluster={c} />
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
