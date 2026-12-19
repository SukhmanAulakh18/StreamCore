import { useQueryClient } from "@tanstack/react-query";
import { useState, type ReactNode } from "react";
import { Link, NavLink, useNavigate } from "react-router";
import type { Me, Role } from "@/api/types";
import { CreateWorkspaceForm } from "@/components/WorkspaceForms";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogTitle } from "@/components/ui/dialog";
import { DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuLabel, DropdownMenuSeparator, DropdownMenuTrigger } from "@/components/ui/dropdown";
import { TooltipProvider } from "@/components/ui/tooltip";
import { cn } from "@/lib/utils";
import { atLeast, useMe } from "@/lib/workspace";
import { signOutFlow } from "@/pages/AccountPage";

const navClass = ({ isActive }: { isActive: boolean }) =>
  cn("rounded-md px-2.5 py-1 text-sm", isActive ? "bg-surface-2 text-fg" : "text-muted hover:text-fg");

export const roleTone = (r: Role) => (r === "owner" ? "accent" : r === "admin" ? "ok" : "neutral");

function Switcher({ me, current }: { me: Me; current: string | undefined }) {
  const [create, setCreate] = useState(false);
  const active = me.workspaces.find((m) => m.workspace.slug === current);
  return (
    <>
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button size="sm" aria-label="Switch workspace" className="max-w-56">
            <span className="truncate">{active ? active.workspace.name : "Workspaces"}</span>
            <span aria-hidden className="text-muted">
              ▾
            </span>
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent>
          <DropdownMenuLabel>Workspaces</DropdownMenuLabel>
          {me.workspaces.map((m) => (
            <DropdownMenuItem key={m.workspace.id} asChild>
              <Link to={`/w/${encodeURIComponent(m.workspace.slug)}`} aria-current={m.workspace.slug === current ? "true" : undefined}>
                <span className="min-w-0">
                  <span className={cn("block truncate", m.workspace.slug === current && "font-semibold")}>{m.workspace.name}</span>
                  <span className="num block truncate text-xs text-muted">{m.workspace.slug}</span>
                </span>
                <Badge tone={roleTone(m.role)}>{m.role}</Badge>
              </Link>
            </DropdownMenuItem>
          ))}
          <DropdownMenuSeparator />
          <DropdownMenuItem onSelect={() => setCreate(true)}>Create workspace…</DropdownMenuItem>
        </DropdownMenuContent>
      </DropdownMenu>
      <Dialog open={create} onOpenChange={setCreate}>
        <DialogContent>
          <DialogTitle>Create workspace</DialogTitle>
          <DialogDescription>You become its owner. Clusters, members and keys belong to a workspace.</DialogDescription>
          <div className="mt-4">
            <CreateWorkspaceForm onDone={() => setCreate(false)} onCancel={() => setCreate(false)} />
          </div>
        </DialogContent>
      </Dialog>
    </>
  );
}

function UserMenu({ me }: { me: Me }) {
  const qc = useQueryClient();
  const navigate = useNavigate();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button size="sm" variant="ghost" aria-label="Account menu" className="max-w-48">
          <span className="truncate">{me.user.displayName}</span>
          <span aria-hidden className="text-muted">
            ▾
          </span>
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">
        <DropdownMenuLabel className="truncate">{me.user.email}</DropdownMenuLabel>
        <DropdownMenuItem asChild>
          <Link to="/account">Account</Link>
        </DropdownMenuItem>
        <DropdownMenuItem onSelect={() => void signOutFlow(qc, navigate)()}>Sign out</DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

/** App chrome. `workspace` is set inside /w/:ws; navigation hides what the role cannot use (convenience only). */
export function Shell({ workspace, children }: { workspace?: { slug: string; role: Role } | undefined; children: ReactNode }) {
  const me = useMe();
  const base = workspace ? `/w/${encodeURIComponent(workspace.slug)}` : null;
  const role = workspace?.role;
  return (
    <TooltipProvider delayDuration={200}>
      <a href="#main" className="sr-only focus:not-sr-only focus:absolute focus:z-50 focus:bg-surface focus:p-2">
        Skip to content
      </a>
      <header className="border-b border-border bg-surface">
        <div className="mx-auto flex min-h-12 max-w-6xl flex-wrap items-center gap-x-3 gap-y-1 px-4 py-1.5">
          <Link to="/" className="mr-1 flex items-center gap-2 font-semibold tracking-tight">
            <span aria-hidden className="inline-block h-4 w-4 rounded-sm bg-accent" />
            StreamCore
          </Link>
          {me.data ? <Switcher me={me.data} current={workspace?.slug} /> : null}
          {role ? (
            <Badge tone={roleTone(role)} title="Your role in this workspace" aria-label={`Your role: ${role}`}>
              {role}
            </Badge>
          ) : null}
          {base ? (
            <nav aria-label="Workspace" className="flex flex-wrap items-center gap-1">
              <NavLink to={base} end className={navClass}>
                Clusters
              </NavLink>
              <NavLink to={`${base}/replays`} className={navClass}>
                Replays
              </NavLink>
              <NavLink to={`${base}/lab`} className={navClass}>
                Lab
              </NavLink>
              <NavLink to={`${base}/members`} className={navClass}>
                Members
              </NavLink>
              {atLeast(role, "admin") ? (
                <>
                  <NavLink to={`${base}/invites`} className={navClass}>
                    Invites
                  </NavLink>
                  <NavLink to={`${base}/api-keys`} className={navClass}>
                    API keys
                  </NavLink>
                  <NavLink to={`${base}/audit`} className={navClass}>
                    Audit
                  </NavLink>
                </>
              ) : null}
            </nav>
          ) : null}
          <div className="ml-auto">{me.data ? <UserMenu me={me.data} /> : null}</div>
        </div>
      </header>
      <main id="main" className="mx-auto max-w-6xl px-4 py-6">
        {children}
      </main>
    </TooltipProvider>
  );
}
