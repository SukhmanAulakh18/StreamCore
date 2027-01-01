import { useQuery } from "@tanstack/react-query";
import { useEffect, useRef } from "react";
import { Link, NavLink, Navigate, Outlet, Route, Routes, useLocation, useNavigate, useParams } from "react-router";
import { api, ApiError } from "@/api/client";
import { getLastWorkspace, loginPath, setLastWorkspace, setUnauthorizedListener } from "@/api/session";
import { Badge } from "@/components/ui/badge";
import { Shell } from "@/components/Shell";
import { CreateWorkspaceForm } from "@/components/WorkspaceForms";
import { ClusterAddress, EmptyState, ErrorState, Loading } from "@/components/states";
import { cn } from "@/lib/utils";
import { WorkspaceContext, useMe, useWs } from "@/lib/workspace";
import { AccountPage } from "@/pages/AccountPage";
import { ClustersPage } from "@/pages/ClustersPage";
import { TopicsPage } from "@/pages/TopicsPage";
import { TopicPage } from "@/pages/TopicPage";
import { GroupsPage } from "@/pages/GroupsPage";
import { GroupPage } from "@/pages/GroupPage";
import { LivePage } from "@/pages/LivePage";
import { NotFoundPage } from "@/pages/NotFoundPage";
import { LoginPage } from "@/pages/LoginPage";
import { RegisterPage } from "@/pages/RegisterPage";
import { ResetPasswordPage } from "@/pages/ResetPasswordPage";
import { InvitePage } from "@/pages/InvitePage";
import { MembersPage } from "@/pages/MembersPage";
import { SettingsPage } from "@/pages/SettingsPage";
import { InvitesPage } from "@/pages/InvitesPage";
import { ApiKeysPage } from "@/pages/ApiKeysPage";
import { AuditPage } from "@/pages/AuditPage";
import { DlqsPage } from "@/pages/DlqsPage";
import { ReplaysPage } from "@/pages/ReplaysPage";
import { OffsetResetDetailPage } from "@/pages/OffsetResetDetailPage";
import { OffsetResetsPage } from "@/pages/OffsetResetsPage";
import { ReplayJobPage } from "@/pages/ReplayJobPage";
import { LabPage } from "@/pages/LabPage";
import { LabRunsPage } from "@/pages/LabRunsPage";
import { LabRunPage } from "@/pages/LabRunPage";
import { DiagnosticsPage } from "@/pages/DiagnosticsPage";
import { DiagnosticReportPage } from "@/pages/DiagnosticReportPage";
import { IconDiagnostics } from "@/components/icons";

/** Sends the user to /login?next=<current path> whenever any API call answers 401. */
function AuthBridge() {
  const navigate = useNavigate();
  const loc = useLocation();
  const here = useRef("/");
  here.current = loc.pathname + loc.search;
  useEffect(() => {
    setUnauthorizedListener(() => {
      if (/^\/(login|register|invite\/)/.test(here.current)) return;
      navigate(loginPath(here.current), { replace: true });
    });
    return () => setUnauthorizedListener(null);
  }, [navigate]);
  return null;
}

/** Boot guard: GET /me; a 401 means sign in. */
function AuthGate() {
  const me = useMe();
  const loc = useLocation();
  if (me.isPending) return <Loading label="Checking session" />;
  if (me.isError) {
    if (me.error instanceof ApiError && me.error.status === 401) return <Navigate to={loginPath(loc.pathname + loc.search)} replace />;
    return (
      <div className="mx-auto max-w-xl p-6">
        <ErrorState error={me.error} onRetry={() => void me.refetch()} />
      </div>
    );
  }
  return <Outlet />;
}

function Home() {
  const me = useMe();
  const { state } = useLocation();
  if (!me.data) return null;
  const slugs = me.data.workspaces.map((m) => m.workspace.slug);
  const last = getLastWorkspace();
  const target = last && slugs.includes(last) ? last : slugs[0];
  if (target) return <Navigate to={`/w/${encodeURIComponent(target)}`} state={state} replace />;
  return (
    <Shell>
      <div className="mx-auto max-w-md">
        <h1 className="mb-1 text-[1.55rem] font-semibold tracking-tight">Create your first workspace</h1>
        <p className="mb-4 text-sm text-muted">You are not a member of any workspace yet. Create one, or open an invite link someone sent you.</p>
        <div className="card p-5">
          <CreateWorkspaceForm />
        </div>
      </div>
    </Shell>
  );
}

function AccountLayout() {
  return (
    <Shell>
      <AccountPage />
    </Shell>
  );
}

function WorkspaceLayout() {
  const ws = useWs();
  const me = useMe();
  const m = me.data?.workspaces.find((x) => x.workspace.slug === ws);
  useEffect(() => {
    if (m) setLastWorkspace(m.workspace.slug);
  }, [m]);
  if (!m) {
    return (
      <Shell>
        <EmptyState title="Workspace not found">
          <p>It does not exist, or you are not a member of it.</p>
          <p className="mt-2">
            <Link to="/" className="text-accent underline">
              Back to your workspaces
            </Link>
          </p>
        </EmptyState>
      </Shell>
    );
  }
  return (
    <WorkspaceContext.Provider value={{ slug: m.workspace.slug, name: m.workspace.name, role: m.role }}>
      <Shell workspace={{ slug: m.workspace.slug, role: m.role }}>
        <Outlet />
      </Shell>
    </WorkspaceContext.Provider>
  );
}

/** Phase 3 URLs (/clusters/...) now live under the `local` workspace. */
function LegacyRedirect() {
  const loc = useLocation();
  if (/^\/clusters\/?$/.test(loc.pathname)) return <Navigate to={`/w/local${loc.search}`} replace />;
  return <Navigate to={`/w/local${loc.pathname}${loc.search}${loc.hash}`} replace />;
}

const tabClass = ({ isActive }: { isActive: boolean }) =>
  cn(
    "shrink-0 whitespace-nowrap border-b-2 px-3 py-2 text-sm font-medium transition-colors",
    isActive ? "border-accent text-fg" : "border-transparent text-muted hover:text-fg",
  );

function ClusterLayout() {
  const { clusterId = "" } = useParams();
  const ws = useWs();
  const q = useQuery({ queryKey: ["cluster", ws, clusterId], queryFn: ({ signal }) => api.getCluster(ws, clusterId, signal) });
  if (q.isPending) return <Loading label="Loading cluster" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const wsBase = `/w/${encodeURIComponent(ws)}`;
  const base = `${wsBase}/clusters/${encodeURIComponent(clusterId)}`;
  return (
    <ClusterAddress.Provider value={q.data.bootstrapServers}>
    <div>
      <nav aria-label="Breadcrumb" className="mb-1.5 text-sm text-muted">
        <Link to={wsBase} className="hover:text-fg hover:underline">
          Clusters
        </Link>
        <span aria-hidden> / </span>
        <span aria-current="page">{q.data.name}</span>
      </nav>
      <div className="mb-4 flex flex-wrap items-center gap-x-3 gap-y-1">
        <h1 className="text-[1.55rem] leading-tight font-semibold tracking-tight">{q.data.name}</h1>
        {q.data.isSandbox ? (
          <Badge tone="sandbox" dot>
            Sandbox
          </Badge>
        ) : (
          <Badge tone="danger" dot>
            Production
          </Badge>
        )}
        <code className="max-w-full break-all rounded-md bg-surface-2 px-2 py-0.5 font-mono text-xs text-muted ring-1 ring-border ring-inset">{q.data.bootstrapServers}</code>
      </div>
      <nav aria-label="Cluster sections" className="mb-6 flex flex-wrap gap-1 shadow-[inset_0_-1px_0_var(--border)]">
        <NavLink to={`${base}/topics`} className={tabClass}>
          Topics
        </NavLink>
        <NavLink to={`${base}/groups`} className={tabClass}>
          Consumer groups
        </NavLink>
        <NavLink to={`${base}/live`} className={tabClass}>
          Live
        </NavLink>
        <NavLink to={`${base}/dlqs`} className={tabClass}>
          DLQs
        </NavLink>
        <NavLink to={`${base}/diagnostics`} className={(s) => cn(tabClass(s), "inline-flex items-center gap-1.5")}>
          <IconDiagnostics className="size-3.5" />
          Diagnostics
        </NavLink>
      </nav>
      <Outlet />
    </div>
    </ClusterAddress.Provider>
  );
}

export function App() {
  return (
    <>
      <AuthBridge />
      <Routes>
        <Route path="login" element={<LoginPage />} />
        <Route path="register" element={<RegisterPage />} />
        <Route path="reset-password" element={<ResetPasswordPage />} />
        <Route path="invite/:token" element={<InvitePage />} />
        <Route element={<AuthGate />}>
          <Route index element={<Home />} />
          <Route path="account" element={<AccountLayout />} />
          <Route path="w/:ws" element={<WorkspaceLayout />}>
            <Route index element={<ClustersPage />} />
            <Route path="clusters" element={<Navigate to=".." relative="path" replace />} />
            <Route path="clusters/:clusterId" element={<ClusterLayout />}>
              <Route index element={<Navigate to="topics" replace />} />
              <Route path="topics" element={<TopicsPage />} />
              <Route path="topics/:topic" element={<TopicPage />} />
              <Route path="groups" element={<GroupsPage />} />
              <Route path="groups/:groupId" element={<GroupPage />} />
              <Route path="live" element={<LivePage />} />
              <Route path="dlqs" element={<DlqsPage />} />
              <Route path="diagnostics" element={<DiagnosticsPage />} />
              <Route path="diagnostics/:reportId" element={<DiagnosticReportPage />} />
            </Route>
            <Route path="replays" element={<ReplaysPage />} />
            <Route path="replays/:replayId" element={<ReplayJobPage />} />
            <Route path="offset-resets" element={<OffsetResetsPage />} />
            <Route path="offset-resets/:offsetResetId" element={<OffsetResetDetailPage />} />
            <Route path="lab" element={<LabPage />} />
            <Route path="lab/runs" element={<LabRunsPage />} />
            <Route path="lab/runs/:runId" element={<LabRunPage />} />
            <Route path="members" element={<MembersPage />} />
            <Route path="settings" element={<SettingsPage />} />
            {["guardrails", "webhooks", "scim", "sso"].map((p) => (
              <Route key={p} path={p} element={<Navigate to="../settings" relative="path" replace />} />
            ))}
            <Route path="invites" element={<InvitesPage />} />
            <Route path="api-keys" element={<ApiKeysPage />} />
            <Route path="audit" element={<AuditPage />} />
            <Route path="*" element={<NotFoundPage />} />
          </Route>
          <Route path="clusters/*" element={<LegacyRedirect />} />
          <Route path="*" element={<AccountShellNotFound />} />
        </Route>
      </Routes>
    </>
  );
}

function AccountShellNotFound() {
  return (
    <Shell>
      <NotFoundPage />
    </Shell>
  );
}
