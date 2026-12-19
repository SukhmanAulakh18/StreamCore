import { useEffect, useState } from "react";
import { streamUrl } from "@/api/client";
import type { Problem, StreamSample } from "@/api/types";

export type StreamState = "connecting" | "live" | "reconnecting" | "closed";

export interface LiveData {
  state: StreamState;
  /** Server-reported problem from an `error` event (Kafka unreachable); the stream stays open. */
  problem: Problem | null;
  lastAt: string | null;
  groups: Map<string, (number | null)[]>;
  topics: Map<string, (number | null)[]>;
  /** Latest values for display. */
  latestGroups: Map<string, number>;
  latestTopics: Map<string, number | null>;
}

export const HISTORY = 60;

const empty = (): LiveData => ({
  state: "connecting",
  problem: null,
  lastAt: null,
  groups: new Map(),
  topics: new Map(),
  latestGroups: new Map(),
  latestTopics: new Map(),
});

function push(m: Map<string, (number | null)[]>, key: string, v: number | null) {
  const arr = [...(m.get(key) ?? []), v];
  m.set(key, arr.length > HISTORY ? arr.slice(arr.length - HISTORY) : arr);
}

export function useLiveStream(ws: string, clusterId: string): LiveData {
  const [data, setData] = useState<LiveData>(empty);

  useEffect(() => {
    setData(empty());
    const es = new EventSource(streamUrl(ws, clusterId));

    es.onopen = () => setData((d) => ({ ...d, state: "live" }));
    es.addEventListener("sample", (ev) => {
      let s: StreamSample;
      try {
        s = JSON.parse((ev as MessageEvent<string>).data) as StreamSample;
      } catch {
        return;
      }
      setData((d) => {
        const groups = new Map(d.groups);
        const topics = new Map(d.topics);
        const latestGroups = new Map<string, number>();
        const latestTopics = new Map<string, number | null>();
        for (const g of s.groups) {
          push(groups, g.groupId, g.totalLag);
          latestGroups.set(g.groupId, g.totalLag);
        }
        for (const t of s.topics) {
          push(topics, t.name, t.recordsPerSecond);
          latestTopics.set(t.name, t.recordsPerSecond);
        }
        return { state: "live", problem: null, lastAt: s.at, groups, topics, latestGroups, latestTopics };
      });
    });
    // Two different things share the name "error": a server `error` event carrying a Problem
    // body, and the browser's own connection failure event (no data).
    es.addEventListener("error", (ev) => {
      const data = (ev as MessageEvent<unknown>).data;
      if (typeof data === "string" && data) {
        try {
          const problem = JSON.parse(data) as Problem;
          setData((d) => ({ ...d, problem }));
          return;
        } catch {
          /* fall through to connection state */
        }
      }
      setData((d) => ({ ...d, state: es.readyState === EventSource.CLOSED ? "closed" : "reconnecting" }));
    });

    return () => es.close();
  }, [ws, clusterId]);

  return data;
}
