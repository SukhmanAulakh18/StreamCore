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
