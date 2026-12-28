import { useQuery } from "@tanstack/react-query";
import { createContext, useContext } from "react";
import { useParams } from "react-router";
import { api } from "@/api/client";
import type { Role } from "@/api/types";

export const ROLES: Role[] = ["viewer", "operator", "admin", "owner"];
const RANK: Record<Role, number> = { viewer: 0, operator: 1, admin: 2, owner: 3 };

export const atLeast = (role: Role | undefined, min: Role): boolean => role !== undefined && RANK[role] >= RANK[min];

/** Roles the caller may hand out: up to their own (owners only by owners), optionally capped. */
export const grantableRoles = (caller: Role | undefined, cap: Role = "owner"): Role[] =>
  ROLES.filter((r) => caller !== undefined && RANK[r] <= RANK[caller] && RANK[r] <= RANK[cap]);

export interface WorkspaceInfo {
  slug: string;
  name: string;
  role: Role;
}
export const WorkspaceContext = createContext<WorkspaceInfo | null>(null);

/** Slug from the URL (`/w/:ws/...`). */
export function useWs(): string {
  return useParams().ws ?? "";
}

/** The caller's role in the current workspace, or undefined outside the workspace layout. */
export function useRole(): Role | undefined {
  return useContext(WorkspaceContext)?.role;
}

/**
 * Convenience for hiding controls the role cannot use. Unknown role counts as allowed: the
 * server is the authority and every 403 is rendered.
 */
export function useCan(min: Role): boolean {
  const role = useRole();
  return role === undefined ? true : atLeast(role, min);
}

export function useMe({ enabled = true }: { enabled?: boolean } = {}) {
  return useQuery({
    enabled,
    queryKey: ["me"],
    queryFn: ({ signal }) => api.getMe(signal),
    staleTime: 60_000,
    retry: false,
  });
}
