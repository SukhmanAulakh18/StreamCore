import { useQuery } from "@tanstack/react-query";
import { useId, useState, type FormEvent } from "react";
import { api } from "@/api/client";
import type { EventQuery, KafkaEvent, PartitionInfo, Payload } from "@/api/types";
import { EmptyState, ErrorState, Loading } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogTitle } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Select } from "@/components/ui/select";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtBytes, fmtInt, fmtTime } from "@/lib/utils";

// SECURITY (T-6): payload text, keys and header values are only ever rendered as React text
// children. Never dangerouslySetInnerHTML / innerHTML, and never into href, src or style.

type Mode = "earliest" | "offset" | "newest";

function prettyJson(p: Payload): string {
  if (p.encoding !== "json" || p.truncated) return p.text;
  try {
    return JSON.stringify(JSON.parse(p.text), null, 2);
  } catch {
    return p.text;
  }
}

function PayloadBadges({ p }: { p: Payload | null }) {
  if (!p) return null;
  return (
    <>
      {p.encoding === "base64" ? <Badge tone="accent">base64</Badge> : null}
      {p.truncated ? <Badge tone="warn">truncated</Badge> : null}
      {p.redacted ? <Badge tone="danger">redacted</Badge> : null}
    </>
  );
}

function PayloadBlock({ title, p }: { title: string; p: Payload | null }) {
  return (
    <section className="mt-5" aria-label={title}>
      <div className="mb-1 flex flex-wrap items-center gap-2">
        <h3 className="text-sm font-semibold">{title}</h3>
        {p ? (
          <>
            <Badge>{p.encoding}</Badge>
            <PayloadBadges p={p} />
            <span className="num text-xs text-muted">{fmtBytes(p.sizeBytes)}</span>
          </>
        ) : null}
      </div>
      {p ? (
        <pre className="max-h-96 overflow-auto rounded-md border border-border bg-surface-2 p-3 font-mono text-xs break-all whitespace-pre-wrap">{prettyJson(p)}</pre>
      ) : (
        <p className="text-sm text-muted">null</p>
      )}
    </section>
  );
}

export function EventDetails({ event, onClose }: { event: KafkaEvent | null; onClose: () => void }) {
  return (
    <Dialog open={event !== null} onOpenChange={(o) => !o && onClose()}>
      <DialogContent side="right">
        {event ? (
          <>
            <DialogTitle>
              Event at offset <span className="num">{event.offset}</span>
            </DialogTitle>
            <DialogDescription>
              Partition <span className="num">{event.partition}</span> · <span className="num">{fmtTime(event.timestamp)}</span>
            </DialogDescription>
            <PayloadBlock title="Key" p={event.key} />
            <PayloadBlock title="Value" p={event.value} />
            <section className="mt-5" aria-label="Headers">
              <h3 className="mb-1 text-sm font-semibold">
                Headers <span className="num font-normal text-muted">({event.headers.length})</span>
              </h3>
              {event.headers.length === 0 ? (
                <p className="text-sm text-muted">No headers.</p>
              ) : (
                <Table>
                  <THead>
                    <TR>
                      <TH>Key</TH>
                      <TH>Value</TH>
                    </TR>
                  </THead>
                  <TBody>
                    {event.headers.map((h, i) => (
                      <TR key={`${h.key}-${i}`}>
                        <TD className="font-mono text-xs break-all">{h.key}</TD>
                        <TD className="font-mono text-xs break-all">
                          {h.value ? h.value.text : <span className="text-muted">null</span>} <PayloadBadges p={h.value} />
                        </TD>
                      </TR>
                    ))}
                  </TBody>
                </Table>
              )}
            </section>
            <div className="mt-6 flex justify-end">
              <DialogClose asChild>
                <Button>Close</Button>
              </DialogClose>
            </div>
          </>
        ) : null}
      </DialogContent>
    </Dialog>
  );
}

export function EventRow({ e, onOpen }: { e: KafkaEvent; onOpen: (e: KafkaEvent) => void }) {
  return (
    <TR>
      <TD className="num whitespace-nowrap">
        <button type="button" className="cursor-pointer text-accent underline-offset-2 hover:underline" onClick={() => onOpen(e)} aria-label={`Open event at offset ${e.offset}`}>
          {e.offset}
        </button>
      </TD>
      <TD className="num whitespace-nowrap text-muted">{fmtTime(e.timestamp)}</TD>
      <TD className="max-w-40 truncate font-mono text-xs">{e.key ? e.key.text : <span className="text-muted">null</span>}</TD>
      <TD className="max-w-md font-mono text-xs">
        <div className="flex items-center gap-1.5">
          <span className="truncate">{e.value ? e.value.text : <span className="text-muted">null</span>}</span>
          <PayloadBadges p={e.value} />
        </div>
      </TD>
      <TD className="num text-right">{e.headers.length}</TD>
    </TR>
  );
}

export function EventBrowser({ ws, clusterId, topic, partitions }: { ws: string; clusterId: string; topic: string; partitions: PartitionInfo[] }) {
  const formId = useId();
  const [partition, setPartition] = useState(String(partitions[0]?.partition ?? 0));
  const [mode, setMode] = useState<Mode>("earliest");
  const [offset, setOffset] = useState("0");
  const [newest, setNewest] = useState("50");
  const [limit, setLimit] = useState("50");
  const [filter, setFilter] = useState("");
  const [submitted, setSubmitted] = useState<EventQuery | null>(null);
  const [open, setOpen] = useState<KafkaEvent | null>(null);

  const q = useQuery({
    queryKey: ["events", ws, clusterId, topic, submitted],
    queryFn: ({ signal }) => api.browseEvents(ws, clusterId, topic, submitted as EventQuery, signal),
    enabled: submitted !== null,
    staleTime: 0,
  });

  const submit = (ev: FormEvent) => {
    ev.preventDefault();
    const base: EventQuery = { partition: Number(partition), limit: Math.min(200, Math.max(1, Number(limit) || 50)) };
    if (filter.trim()) base.filter = filter.trim();
    if (mode === "offset") base.fromOffset = Math.max(0, Math.floor(Number(offset) || 0));
    if (mode === "newest") base.fromEnd = Math.min(10000, Math.max(1, Math.floor(Number(newest) || 50)));
    setSubmitted(base);
  };

  const nextPage = (next: number) => {
    if (!submitted) return;
    const { fromEnd: _drop, ...rest } = submitted;
    void _drop;
    setSubmitted({ ...rest, fromOffset: next });
  };

  const d = q.data;
  return (
    <section aria-labelledby={`${formId}-h`} className="mt-8">
      <h2 id={`${formId}-h`} className="mb-3 text-base font-semibold">
        Browse events
      </h2>
      <form onSubmit={submit} className="flex flex-wrap items-end gap-3 rounded-lg border border-border bg-surface p-3">
        <div>
          <span className="mb-1 block text-xs font-medium text-muted">Partition</span>
          <Select
            label="Partition"
            value={partition}
            onValueChange={setPartition}
            options={partitions.map((p) => ({ value: String(p.partition), label: String(p.partition) }))}
          />
        </div>
        <fieldset className="m-0 border-0 p-0">
          <legend className="mb-1 text-xs font-medium text-muted">Start at</legend>
          <div className="flex h-9 items-center gap-3 text-sm">
            {(
              [
                ["earliest", "Earliest"],
                ["offset", "Offset"],
                ["newest", "Newest N"],
              ] as const
            ).map(([v, l]) => (
              <label key={v} className="flex cursor-pointer items-center gap-1.5">
                <input type="radio" name={`${formId}-mode`} className="accent-[var(--accent)]" checked={mode === v} onChange={() => setMode(v)} />
                {l}
              </label>
            ))}
          </div>
        </fieldset>
        {mode === "offset" ? (
          <div className="w-28">
            <label htmlFor={`${formId}-o`} className="mb-1 block text-xs font-medium text-muted">
              From offset
            </label>
            <Input id={`${formId}-o`} className="num" type="number" min={0} value={offset} onChange={(e) => setOffset(e.target.value)} />
          </div>
        ) : null}
        {mode === "newest" ? (
          <div className="w-28">
            <label htmlFor={`${formId}-n`} className="mb-1 block text-xs font-medium text-muted">
              Newest records
            </label>
            <Input id={`${formId}-n`} className="num" type="number" min={1} max={10000} value={newest} onChange={(e) => setNewest(e.target.value)} />
          </div>
        ) : null}
        <div className="w-20">
          <label htmlFor={`${formId}-l`} className="mb-1 block text-xs font-medium text-muted">
            Limit
          </label>
          <Input id={`${formId}-l`} className="num" type="number" min={1} max={200} value={limit} onChange={(e) => setLimit(e.target.value)} />
        </div>
        <div className="min-w-48 flex-1">
          <label htmlFor={`${formId}-f`} className="mb-1 block text-xs font-medium text-muted">
            Filter (key or value contains)
          </label>
          <Input id={`${formId}-f`} maxLength={200} value={filter} onChange={(e) => setFilter(e.target.value)} />
        </div>
        <Button type="submit" variant="primary">
          Browse
        </Button>
      </form>

      <div className="mt-4" aria-live="polite">
        {submitted === null ? (
          <p className="text-sm text-muted">Choose a partition and start point, then Browse. Values are redacted by field name and previews are truncated by the server.</p>
        ) : q.isPending ? (
          <Loading label="Reading events" />
        ) : q.isError ? (
          <ErrorState error={q.error} onRetry={() => void q.refetch()} />
        ) : d ? (
          <>
            <p className="mb-2 text-sm text-muted">
              Partition <span className="num text-fg">{d.partition}</span> spans offsets <span className="num text-fg">{fmtInt(d.startOffset)}</span> to <span className="num text-fg">{fmtInt(d.endOffset)}</span>. Scanned <span className="num text-fg">{fmtInt(d.scanned)}</span> records, showing <span className="num text-fg">{d.items.length}</span>.
            </p>
            {d.scanLimitReached ? (
              <p role="status" className="mb-3 rounded-md border border-warn/40 bg-warn-soft px-3 py-2 text-sm text-warn">
                Scan limit reached before enough matches were found. Use Next page to keep searching from offset <span className="num">{d.nextOffset ?? "–"}</span>.
              </p>
            ) : null}
            {d.items.length === 0 ? (
              <EmptyState title="No events in this page">{submitted.filter ? "Nothing matched the filter in the scanned range." : "The partition has no records at or after this offset."}</EmptyState>
            ) : (
              <Table>
                <THead>
                  <TR>
                    <TH>Offset</TH>
                    <TH>Timestamp</TH>
                    <TH>Key</TH>
                    <TH>Value</TH>
                    <TH className="text-right">Headers</TH>
                  </TR>
                </THead>
                <TBody>
                  {d.items.map((e) => (
                    <EventRow key={`${e.partition}-${e.offset}`} e={e} onOpen={setOpen} />
                  ))}
                </TBody>
              </Table>
            )}
            <div className="mt-3 flex items-center gap-3">
              {d.nextOffset !== null ? (
                <Button onClick={() => nextPage(d.nextOffset as number)} disabled={q.isFetching}>
                  Next page
                </Button>
              ) : (
                <span className="text-sm text-muted">End of partition reached.</span>
              )}
            </div>
          </>
        ) : null}
      </div>
      <EventDetails event={open} onClose={() => setOpen(null)} />
    </section>
  );
}
