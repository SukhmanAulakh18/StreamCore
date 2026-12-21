import { useParams } from "react-router";
import { useWs } from "@/lib/workspace";
import { Sparkline } from "@/components/Sparkline";
import { EmptyState } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { useLiveStream, HISTORY, type StreamState } from "@/lib/useLiveStream";
import { fmtInt, fmtRate, fmtTime } from "@/lib/utils";

const stateLabel: Record<StreamState, string> = {
  connecting: "Connecting",
  live: "Live",
  reconnecting: "Reconnecting",
  closed: "Disconnected",
};

export function LivePage() {
  const { clusterId = "" } = useParams();
  const ws = useWs();
  const live = useLiveStream(ws, clusterId);
  const groups = [...live.latestGroups.entries()].sort(([, a], [, b]) => b - a);
  const topics = [...live.latestTopics.entries()].sort(([a], [b]) => a.localeCompare(b));
  const tone = live.state === "live" ? "ok" : live.state === "connecting" ? "neutral" : "warn";
  return (
    <div className="space-y-6">
      <div className="flex flex-wrap items-center gap-3 text-sm">
        <span role="status" aria-live="polite">
          <Badge tone={tone} dot>
            {stateLabel[live.state]}
          </Badge>
        </span>
        <span className="text-muted">
          {live.lastAt ? (
            <>
              Last sample <span className="num text-fg">{fmtTime(live.lastAt)}</span>
            </>
          ) : (
            "Waiting for the first sample"
          )}
          . Last {HISTORY} samples shown.
        </span>
      </div>

      {live.problem ? (
        <div role="alert" className="rounded-lg border border-warn/40 bg-warn-soft p-3 text-sm">
          <p className="font-medium text-warn">{live.problem.title}</p>
          {live.problem.detail ? <p className="mt-1">{live.problem.detail}</p> : null}
          <p className="mt-1 text-muted">The stream stays open and retries.</p>
        </div>
      ) : null}

      <section aria-labelledby="g-h">
        <h2 id="g-h" className="mb-2 text-sm font-semibold">
          Consumer group lag
        </h2>
        {groups.length === 0 ? (
          <EmptyState title="No samples yet">Consumer groups appear after the first sample arrives.</EmptyState>
        ) : (
          <Table>
            <THead>
              <TR>
                <TH>Group</TH>
                <TH className="text-right">Total lag</TH>
                <TH>Trend</TH>
              </TR>
            </THead>
            <TBody>
              {groups.map(([id, lag]) => {
                const h = live.groups.get(id) ?? [];
                return (
                  <TR key={id}>
                    <TD className="font-mono">{id}</TD>
                    <TD className="num text-right">{fmtInt(lag)}</TD>
                    <TD>
                      <Sparkline values={h} label={`Total lag for group ${id}, last ${h.length} samples, now ${fmtInt(lag)}`} />
                    </TD>
                  </TR>
                );
              })}
            </TBody>
          </Table>
        )}
      </section>

      <section aria-labelledby="t-h">
        <h2 id="t-h" className="mb-2 text-sm font-semibold">
          Topic throughput
        </h2>
        {topics.length === 0 ? (
          <EmptyState title="No samples yet">Non-internal topics appear after the first sample arrives.</EmptyState>
        ) : (
          <Table>
            <THead>
              <TR>
                <TH>Topic</TH>
                <TH className="text-right">Records/s</TH>
                <TH>Trend</TH>
              </TR>
            </THead>
            <TBody>
              {topics.map(([name, rate]) => {
                const h = live.topics.get(name) ?? [];
                return (
                  <TR key={name}>
                    <TD className="font-mono">{name}</TD>
                    <TD className="num text-right">{fmtRate(rate)}</TD>
                    <TD>
                      <Sparkline values={h} label={`Records per second for topic ${name}, last ${h.length} samples, now ${fmtRate(rate)}`} />
                    </TD>
                  </TR>
                );
              })}
            </TBody>
          </Table>
        )}
      </section>
    </div>
  );
}
