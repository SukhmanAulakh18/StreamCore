import { useQueryClient } from "@tanstack/react-query";
import { useState, type ReactNode } from "react";
import { Link, NavLink, useLocation, useNavigate } from "react-router";
import type { Me, Role } from "@/api/types";
import { CreateWorkspaceForm } from "@/components/WorkspaceForms";
import { IconAudit, IconChevron, IconClusters, IconKey, IconLab, IconMail, IconMembers, IconReplay, IconSettings, LogoMark } from "@/components/icons";
import { Status } from "@/components/states";
import { VersionFooter } from "@/components/VersionFooter";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogTitle } from "@/components/ui/dialog";
import { DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuLabel, DropdownMenuSeparator, DropdownMenuTrigger } from "@/components/ui/dropdown";
import { TooltipProvider } from "@/components/ui/tooltip";
import { cn } from "@/lib/utils";
import { atLeast, useMe } from "@/lib/workspace";
import { signOutFlow } from "@/pages/AccountPage";

const navClass = ({ isActive }: { isActive: boolean }) =>
  cn(
    "relative inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap border-b-2 px-2.5 py-2.5 text-sm font-medium transition-colors",
    isActive ? "border-accent text-fg" : "border-transparent text-muted hover:text-fg",
  );

export const roleTone = (r: Role) => (r === "owner" ? "accent" : r === "admin" ? "ok" : "neutral");

function Switcher({ me, current }: { me: Me; current: string | undefined }) {
  const [create, setCreate] = useState(false);
  const active = me.workspaces.find((m) => m.workspace.slug === current);
  return (
    <>
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button size="sm" aria-label="Switch workspace" className="max-w-56 min-w-0 shrink">
            <span className="truncate">{active ? active.workspace.name : "Workspaces"}</span>
            <IconChevron className="size-3.5 text-muted" />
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
          <span aria-hidden className="grid size-5 shrink-0 place-items-center rounded-full bg-accent-soft text-[0.65rem] font-semibold text-accent">
            {me.user.displayName.trim().charAt(0).toUpperCase()}
          </span>
          <span className="hidden truncate sm:inline">{me.user.displayName}</span>
          <IconChevron className="size-3.5 text-muted" />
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
  // Set by the page that redirected here (history state), and gone with the next navigation.
  const { state } = useLocation();
  const notice = (state as { notice?: string } | null)?.notice;
  return (
    <TooltipProvider delayDuration={200}>
      <a href="#main" className="sr-only focus:not-sr-only focus:absolute focus:z-50 focus:m-2 focus:rounded-md focus:bg-surface focus:p-2 focus:shadow-md">
        Skip to content
      </a>
      {/* Not sticky on a phone, where the wrapped navigation would cover a good part of the screen. */}
      <header className="top-0 z-30 sm:sticky border-b border-border bg-surface/95">
        <div className="mx-auto flex h-13 max-w-6xl items-center gap-2 px-4 sm:gap-3">
          <Link to="/" className="flex items-center gap-2 rounded-md text-[1.05rem] tracking-tight" aria-label="StreamCore home">
            <LogoMark size={24} />
            <span aria-hidden className="hidden sm:inline">
              <span className="font-semibold">Stream</span>
              <span className="font-semibold text-accent">Core</span>
            </span>
          </Link>
          {me.data ? (
            <>
              <span aria-hidden className="h-5 w-px rotate-12 bg-border-strong" />
              <Switcher me={me.data} current={workspace?.slug} />
            </>
          ) : null}
          {role ? (
            <Badge tone={roleTone(role)} title="Your role in this workspace" aria-label={`Your role: ${role}`}>
              {role}
            </Badge>
          ) : null}
          <div className="ml-auto shrink-0">{me.data ? <UserMenu me={me.data} /> : null}</div>
        </div>
        {base && role ? (
          <div className="mx-auto max-w-6xl px-4">
            <nav aria-label="Workspace" className="flex flex-wrap items-center gap-x-1">
              <NavLink to={base} end className={navClass}>
                <IconClusters className="size-4" />
                Clusters
              </NavLink>
              <NavLink to={`${base}/replays`} className={navClass}>
                <IconReplay className="size-4" />
                Replays
              </NavLink>
              <NavLink to={`${base}/offset-resets`} className={navClass}>
                <IconReplay className="size-4" />
                Offset resets
              </NavLink>
              <NavLink to={`${base}/lab`} className={navClass}>
                <IconLab className="size-4" />
                Lab
              </NavLink>
              <NavLink to={`${base}/members`} className={navClass}>
                <IconMembers className="size-4" />
                Members
              </NavLink>
              {atLeast(role, "admin") ? (
                <>
                  <NavLink to={`${base}/invites`} className={navClass}>
                    <IconMail className="size-4" />
                    Invites
                  </NavLink>
                  <NavLink to={`${base}/api-keys`} className={navClass}>
                    <IconKey className="size-4" />
                    API keys
                  </NavLink>
                  <NavLink to={`${base}/audit`} className={navClass}>
                    <IconAudit className="size-4" />
                    Audit
                  </NavLink>
                </>
              ) : null}
              <NavLink to={`${base}/settings`} className={navClass}>
                <IconSettings className="size-4" />
                Settings
              </NavLink>
            </nav>
          </div>
        ) : null}
      </header>
      <main id="main" className="sc-enter mx-auto max-w-6xl px-4 pt-7 pb-16">
        <Status className="mb-4">{notice}</Status>
        {children}
      </main>
      <VersionFooter />
    </TooltipProvider>
  );
}
