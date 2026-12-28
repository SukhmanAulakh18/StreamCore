import { useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api } from "@/api/client";
import type { Cluster } from "@/api/types";
import { Field, FormError, toApiError } from "@/components/form";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle } from "@/components/ui/dialog";
import { Select } from "@/components/ui/select";
import { atLeast, useRole } from "@/lib/workspace";

/** Operators on a sandbox, admins elsewhere (ADR-0032). Unknown role counts as allowed: the server decides. */
export function useCanCreateTopic(cluster: Cluster | undefined): boolean {
  const role = useRole();
  return !!cluster && (role === undefined || atLeast(role, cluster.isSandbox ? "operator" : "admin"));
}

const POLICIES = [
  { value: "", label: "Cluster default" },
  { value: "delete", label: "delete" },
  { value: "compact", label: "compact" },
  { value: "compact,delete", label: "compact and delete" },
];
const FIELDS = ["name", "partitions", "replicationFactor", "configs.retention.ms", "configs.cleanup.policy"] as const;

function CreateTopicForm({ ws, cluster, initialName, onCreated }: { ws: string; cluster: Cluster; initialName: string; onCreated: (name: string) => void }) {
  const qc = useQueryClient();
  const [name, setName] = useState(initialName);
  const [partitions, setPartitions] = useState("3");
  const [replication, setReplication] = useState("1");
  const [retention, setRetention] = useState("");
  const [cleanup, setCleanup] = useState("");
  const [confirm, setConfirm] = useState("");
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [busy, setBusy] = useState(false);
  const production = !cluster.isSandbox;
  const valid = !!name && Number(partitions) >= 1 && Number(replication) >= 1 && (!production || confirm === name);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    // The dialog is rendered in a portal, but React still bubbles the submit to a form around it.
    e.stopPropagation();
    if (!valid) return;
    setBusy(true);
    setErr(null);
    const configs = {
      ...(retention.trim() ? { "retention.ms": retention.trim() } : {}),
      ...(cleanup ? { "cleanup.policy": cleanup } : {}),
    };
    try {
      await api.createTopic(ws, cluster.id, {
        name,
        partitions: Number(partitions),
        replicationFactor: Number(replication),
        configs,
        ...(production ? { confirmTopic: confirm } : {}),
      });
      await qc.invalidateQueries({ queryKey: ["topics", ws, cluster.id] });
      onCreated(name);
    } catch (e2) {
      setErr(toApiError(e2));
      setBusy(false);
    }
  };

  return (
    <form onSubmit={(e) => void submit(e)} className="mt-4 space-y-3" noValidate autoComplete="off">
      <Field label="Topic name" required maxLength={249} className="font-mono" value={name} error={err?.fieldMessage("name")} onChange={(e) => setName(e.target.value)} />
      <div className="grid grid-cols-2 gap-3">
        <Field label="Partitions" type="number" min={1} value={partitions} error={err?.fieldMessage("partitions")} onChange={(e) => setPartitions(e.target.value)} />
        <Field label="Replication factor" type="number" min={1} value={replication} error={err?.fieldMessage("replicationFactor")} hint="At most the number of brokers." onChange={(e) => setReplication(e.target.value)} />
      </div>
      <Field label="Retention in milliseconds (optional)" inputMode="numeric" value={retention} error={err?.fieldMessage("configs.retention.ms")} hint="Empty: the cluster default. -1: keep for ever." onChange={(e) => setRetention(e.target.value)} />
      <div>
        <span className="mb-1 block text-sm font-medium">Cleanup policy</span>
        <Select label="Cleanup policy" className="w-full" value={cleanup} options={POLICIES} onValueChange={setCleanup} />
        {err?.fieldMessage("configs.cleanup.policy") ? <p className="mt-1 text-sm text-danger">{err.fieldMessage("configs.cleanup.policy")}</p> : null}
      </div>
      {production ? (
        <Field label="Type the topic name again" className="font-mono" value={confirm} hint="This is a production cluster. StreamCore cannot delete a topic it created." onChange={(e) => setConfirm(e.target.value)} />
      ) : null}
      <FormError error={err} fields={FIELDS} />
      <DialogFooter>
        <DialogClose asChild>
          <Button type="button">Cancel</Button>
        </DialogClose>
        <Button type="submit" variant="primary" disabled={busy || !valid}>
          {busy ? "Creating…" : "Create topic"}
        </Button>
      </DialogFooter>
    </form>
  );
}

export function CreateTopicDialog({
  ws,
  cluster,
  open,
  initialName = "",
  onClose,
  onCreated,
}: {
  ws: string;
  cluster: Cluster;
  open: boolean;
  initialName?: string;
  onClose: () => void;
  onCreated: (name: string) => void;
}) {
  return (
    <Dialog open={open} onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-h-[calc(100vh-2rem)] overflow-y-auto">
        <DialogTitle>Create topic</DialogTitle>
        <DialogDescription>
          Creates a topic on <strong>{cluster.name}</strong>.
        </DialogDescription>
        <CreateTopicForm
          ws={ws}
          cluster={cluster}
          initialName={initialName}
          onCreated={(name) => {
            onCreated(name);
            onClose();
          }}
        />
      </DialogContent>
    </Dialog>
  );
}
