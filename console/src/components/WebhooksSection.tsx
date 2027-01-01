import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api } from "@/api/client";
import type { Webhook, WebhookCreated, WebhookEvent, WebhookFormat } from "@/api/types";
import { Confirm } from "@/components/Confirm";
import { errorMessage, Field, FormError, toApiError } from "@/components/form";
import { ShowOnce } from "@/components/ShowOnce";
import { EmptyState, ErrorState, Loading } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Select } from "@/components/ui/select";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtTime } from "@/lib/utils";
import { useWs } from "@/lib/workspace";

const EVENTS: { value: WebhookEvent; label: string }[] = [
  { value: "diagnostics.finding", label: "Diagnostics found a warning or worse" },
  { value: "lab.run_finished", label: "A lab run finished" },
  { value: "replay.approval_needed", label: "A replay needs a second approver" },
  { value: "offset_reset.approval_needed", label: "An offset reset needs a second approver" },
];
const FORMATS = [
  { value: "json", label: "Signed JSON" },
  { value: "slack", label: "Slack" },
  { value: "pagerduty", label: "PagerDuty" },
];
const tone = { delivered: "ok", pending: "warn", failed: "danger" } as const;

function CreateForm({ ws, onCreated, onClose }: { ws: string; onCreated: () => void; onClose: () => void }) {
  const [name, setName] = useState("");
  const [format, setFormat] = useState<WebhookFormat>("json");
  const [url, setUrl] = useState("");
  const [routingKey, setRoutingKey] = useState("");
  const [events, setEvents] = useState<WebhookEvent[]>([]);
  // The secret lives only in this component's state; closing the dialog unmounts it.
  const [created, setCreated] = useState<WebhookCreated | null>(null);
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [busy, setBusy] = useState(false);
  const pager = format === "pagerduty";

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      const result = await api.createWebhook(ws, {
        name: name.trim(),
        format,
        events,
        ...(pager ? { routingKey: routingKey.trim() } : { url: url.trim() }),
      });
      onCreated();
      if (result.secret) setCreated(result);
      else onClose();
    } catch (e2) {
      setErr(toApiError(e2));
    } finally {
      setBusy(false);
    }
  };

  if (created?.secret) {
    return (
      <div className="space-y-4">
        <DialogTitle>Webhook created</DialogTitle>
        <DialogDescription>
          Use this secret in the receiver of <strong>{created.webhook.name}</strong> to verify each request.
        </DialogDescription>
        <ShowOnce label="Signing secret" value={created.secret} warning="Copy it now. You will not see it again." />
        <DialogFooter>
          <Button variant="primary" onClick={onClose}>
            Done
          </Button>
        </DialogFooter>
      </div>
    );
  }
  return (
    <form onSubmit={(e) => void submit(e)} className="space-y-4" noValidate>
      <DialogTitle>Add webhook</DialogTitle>
      <DialogDescription>Sends the chosen events of this workspace to another system.</DialogDescription>
      <Field label="Name" required autoFocus maxLength={64} value={name} error={err?.fieldMessage("name")} onChange={(e) => setName(e.target.value)} />
      <div>
        <span className="mb-1 block text-sm font-medium">Format</span>
        <Select label="Format" value={format} options={FORMATS} onValueChange={(v) => setFormat(v as WebhookFormat)} />
      </div>
      {pager ? (
        <Field label="Integration (routing) key" type="password" required value={routingKey} error={err?.fieldMessage("routingKey")} onChange={(e) => setRoutingKey(e.target.value)} />
      ) : (
        <Field label={format === "slack" ? "Slack incoming webhook URL" : "URL"} type="url" required value={url} error={err?.fieldMessage("url")} onChange={(e) => setUrl(e.target.value)} />
      )}
      <fieldset className="space-y-1 text-sm">
        <legend className="mb-1 font-medium">Events</legend>
        {EVENTS.map((ev) => (
          <label key={ev.value} className="flex items-center gap-2">
            <input
              type="checkbox"
              checked={events.includes(ev.value)}
              onChange={(e) => setEvents((now) => (e.target.checked ? [...now, ev.value] : now.filter((v) => v !== ev.value)))}
            />
            {ev.label}
          </label>
        ))}
      </fieldset>
      <FormError error={err} fields={pager ? ["name", "routingKey"] : ["name", "url"]} />
      <DialogFooter>
        <DialogClose asChild>
          <Button type="button">Cancel</Button>
        </DialogClose>
        <Button type="submit" variant="primary" disabled={busy || !name.trim() || events.length === 0 || !(pager ? routingKey : url).trim()}>
          {busy ? "Creating…" : "Create webhook"}
        </Button>
      </DialogFooter>
    </form>
  );
}

function CreateDialog({ ws, onCreated }: { ws: string; onCreated: () => void }) {
  const [open, setOpen] = useState(false);
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <Button variant="primary">Add webhook</Button>
      </DialogTrigger>
      <DialogContent>
        <CreateForm ws={ws} onCreated={onCreated} onClose={() => setOpen(false)} />
      </DialogContent>
    </Dialog>
  );
}

function Deliveries({ ws, webhook }: { ws: string; webhook: Webhook }) {
  const q = useQuery({
    queryKey: ["webhook-deliveries", ws, webhook.id],
    queryFn: ({ signal }) => api.listWebhookDeliveries(ws, webhook.id, signal),
  });
  return (
    <div className="space-y-2">
      <div className="flex items-center gap-2">
        <h3 className="text-sm font-semibold">Deliveries of {webhook.name}</h3>
        <Button size="sm" onClick={() => void q.refetch()}>
          Refresh
        </Button>
      </div>
      {q.isPending ? (
        <Loading label="Loading deliveries" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : q.data.items.length === 0 ? (
        <EmptyState title="No deliveries yet">Send a test to check the receiver.</EmptyState>
      ) : (
        <Table>
          <THead>
            <TR>
              <TH>Time</TH>
              <TH>Event</TH>
              <TH>Status</TH>
              <TH>Attempts</TH>
              <TH>Result</TH>
            </TR>
          </THead>
          <TBody>
            {q.data.items.map((d) => (
              <TR key={d.id}>
                <TD className="num whitespace-nowrap text-muted">{fmtTime(d.createdAt)}</TD>
                <TD className="num">{d.event}</TD>
                <TD>
                  <Badge tone={tone[d.status]}>{d.status}</Badge>
                </TD>
                <TD className="num">{d.attempts}</TD>
                <TD className="text-muted">{d.lastError ?? (d.lastStatusCode ? `HTTP ${d.lastStatusCode}` : "")}</TD>
              </TR>
            ))}
          </TBody>
        </Table>
      )}
    </div>
  );
}

/** Signed webhooks (docs/webhooks.md). Only admins and owners see this; the server enforces it. */
export function WebhooksSection() {
  const ws = useWs();
  const qc = useQueryClient();
  const [notice, setNotice] = useState<{ error: boolean; text: string } | null>(null);
  const [selected, setSelected] = useState<string | null>(null);
  const q = useQuery({ queryKey: ["webhooks", ws], queryFn: ({ signal }) => api.listWebhooks(ws, signal) });
  const refresh = async () => {
    await qc.invalidateQueries({ queryKey: ["webhooks", ws] });
    await qc.invalidateQueries({ queryKey: ["webhook-deliveries", ws] });
  };
  const act = async (work: () => Promise<unknown>, done?: string) => {
    setNotice(null);
    try {
      await work();
      await refresh();
      if (done) setNotice({ error: false, text: done });
    } catch (e) {
      setNotice({ error: true, text: errorMessage(e) });
    }
  };
  const open = q.data?.items.find((w) => w.id === selected);

  return (
    <section className="mt-10" aria-label="Webhooks">
      <h2 className="mb-1 text-base font-semibold">Webhooks</h2>
      <p className="mb-3 text-sm text-muted">Send events to your own service, Slack or PagerDuty. Failed deliveries are retried.</p>
      {notice ? (
        <p
          role={notice.error ? "alert" : "status"}
          className={`mb-3 rounded-md border px-3 py-2 text-sm ${notice.error ? "border-danger/40 bg-danger-soft text-danger" : "border-border bg-surface-2"}`}
        >
          {notice.text}
        </p>
      ) : null}
      {q.data?.hostsAllowed === false ? (
        <p role="status" className="mb-3 rounded-md border border-warn/40 bg-warn-soft px-3 py-2 text-sm text-warn">
          No webhook hosts are allowed on this installation. An operator sets <code className="font-mono break-all">STREAMCORE_WEBHOOK_ALLOWED_HOSTS</code>.
        </p>
      ) : null}
      <div className="space-y-3">
        <CreateDialog ws={ws} onCreated={() => void refresh()} />
        {q.isPending ? (
          <Loading label="Loading webhooks" />
        ) : q.isError ? (
          <ErrorState error={q.error} onRetry={() => void q.refetch()} />
        ) : q.data.items.length === 0 ? (
          <EmptyState title="No webhooks">Add one to hear about events outside the console.</EmptyState>
        ) : (
          <Table stack>
            <THead>
              <TR>
                <TH>Name</TH>
                <TH>Target</TH>
                <TH>Events</TH>
                <TH>Status</TH>
                <TH>
                  <span className="sr-only">Actions</span>
                </TH>
              </TR>
            </THead>
            <TBody>
              {q.data.items.map((w) => (
                <TR key={w.id}>
                  <TD className="font-medium">
                    {w.name} <Badge>{w.format}</Badge>
                  </TD>
                  <TD data-label="Address" className="num max-w-xs truncate text-muted">{w.url}</TD>
                  <TD data-label="Events" className="num text-muted">{w.events.join(", ")}</TD>
                  <TD data-label="Status" className="whitespace-nowrap">
                    {w.enabled ? <Badge tone="ok">enabled</Badge> : <Badge tone="warn">disabled</Badge>}{" "}
                    {w.lastDeliveryStatus ? <Badge tone={tone[w.lastDeliveryStatus]}>last: {w.lastDeliveryStatus}</Badge> : null}
                  </TD>
                  <TD className="text-right whitespace-nowrap">
                    <Button size="sm" variant="ghost" aria-label={`Deliveries of ${w.name}`} onClick={() => setSelected(w.id)}>
                      Deliveries
                    </Button>
                    <Button
                      size="sm"
                      variant="ghost"
                      aria-label={`Send test to ${w.name}`}
                      disabled={!w.enabled}
                      onClick={() => {
                        setSelected(w.id);
                        void act(() => api.testWebhook(ws, w.id), "Test queued. Refresh the deliveries in a few seconds.");
                      }}
                    >
                      Send test
                    </Button>
                    <Button size="sm" variant="ghost" aria-label={`${w.enabled ? "Disable" : "Enable"} ${w.name}`} onClick={() => void act(() => api.updateWebhook(ws, w.id, { enabled: !w.enabled }))}>
                      {w.enabled ? "Disable" : "Enable"}
                    </Button>
                    <Confirm
                      label="Delete"
                      ariaLabel={`Delete ${w.name}`}
                      title="Delete webhook?"
                      description={
                        <>
                          <strong>{w.name}</strong> and its delivery log are removed. This cannot be undone.
                        </>
                      }
                      confirmLabel="Delete"
                      onConfirm={async () => {
                        await api.deleteWebhook(ws, w.id);
                        setNotice({ error: false, text: `Webhook ${w.name} deleted.` });
                        await refresh();
                      }}
                    />
                  </TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
        {open ? <Deliveries ws={ws} webhook={open} /> : null}
      </div>
    </section>
  );
}
