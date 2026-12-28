import { useQuery } from "@tanstack/react-query";
import { api } from "@/api/client";
import type { Cluster } from "@/api/types";

/** All clusters of a workspace (one page of up to 200), for pickers and name lookups. */
export function useAllClusters(ws: string) {
  return useQuery({
    queryKey: ["clusters", ws, "all"],
    queryFn: ({ signal }) => api.listClusters(ws, { limit: 200 }, signal),
  });
}

/** Sandboxes first, then by name. */
export function sandboxFirst(clusters: Cluster[]): Cluster[] {
  return [...clusters].sort((a, b) => Number(b.isSandbox) - Number(a.isSandbox) || a.name.localeCompare(b.name));
}

export const clusterLabel = (c: Cluster) => `${c.name} (${c.isSandbox ? "Sandbox" : "Production"})`;

/** True when any bootstrap server is this machine, which for the control plane means its own container. */
export const isLocalhost = (bootstrap: string) => bootstrap.split(",").some((s) => /^\s*(localhost|127\.0\.0\.1|\[?::1\]?)(:|\s*$)/i.test(s));

export const unreachableMessage = (bootstrap: string) => `StreamCore could not reach the cluster at ${bootstrap}. Check that the address is reachable from the control plane, not just from your machine.`;

export const LOCALHOST_HINT = "localhost means the control plane's own machine or container, not yours. With Docker Compose, use the Kafka service name, for example kafka:9092.";
