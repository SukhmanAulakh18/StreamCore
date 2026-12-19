import { Link, NavLink, Navigate, Outlet, Route, Routes, useParams } from "react-router";
import { useQuery } from "@tanstack/react-query";
import { api } from "@/api/client";
import { TooltipProvider } from "@/components/ui/tooltip";
import { ErrorState, Loading } from "@/components/states";
import { cn } from "@/lib/utils";
import { ClustersPage } from "@/pages/ClustersPage";
import { TopicsPage } from "@/pages/TopicsPage";
import { TopicPage } from "@/pages/TopicPage";
import { GroupsPage } from "@/pages/GroupsPage";
import { GroupPage } from "@/pages/GroupPage";
import { LivePage } from "@/pages/LivePage";
import { NotFoundPage } from "@/pages/NotFoundPage";

function Shell() {
  return (
    <TooltipProvider delayDuration={200}>
      <a href="#main" className="sr-only focus:not-sr-only focus:absolute focus:z-50 focus:bg-surface focus:p-2">
        Skip to content
      </a>
      <header className="border-b border-border bg-surface">
        <div className="mx-auto flex h-12 max-w-6xl items-center gap-4 px-4">
          <Link to="/" className="flex items-center gap-2 font-semibold tracking-tight">
            <span aria-hidden className="inline-block h-4 w-4 rounded-sm bg-accent" />
            StreamCore
          </Link>
          <span className="text-xs text-muted">Console · read-only Kafka inspection</span>
        </div>
      </header>
      <main id="main" className="mx-auto max-w-6xl px-4 py-6">
        <Outlet />
      </main>
    </TooltipProvider>
  );
}

const tabClass = ({ isActive }: { isActive: boolean }) =>
  cn(
    "-mb-px border-b-2 px-3 py-2 text-sm",
    isActive ? "border-accent text-fg" : "border-transparent text-muted hover:text-fg",
  );

function ClusterLayout() {
  const { clusterId = "" } = useParams();
  const q = useQuery({ queryKey: ["cluster", clusterId], queryFn: ({ signal }) => api.getCluster(clusterId, signal) });
  if (q.isPending) return <Loading label="Loading cluster" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const base = `/clusters/${encodeURIComponent(clusterId)}`;
  return (
    <div>
      <nav aria-label="Breadcrumb" className="mb-1 text-sm text-muted">
        <Link to="/" className="hover:text-fg">
          Clusters
        </Link>
        <span aria-hidden> / </span>
        <span aria-current="page">{q.data.name}</span>
      </nav>
      <div className="mb-3 flex flex-wrap items-baseline gap-x-4">
        <h1 className="text-xl font-semibold tracking-tight">{q.data.name}</h1>
        <code className="num text-sm text-muted">{q.data.bootstrapServers}</code>
      </div>
      <nav aria-label="Cluster sections" className="mb-5 flex gap-1 border-b border-border">
        <NavLink to={`${base}/topics`} className={tabClass}>
          Topics
        </NavLink>
        <NavLink to={`${base}/groups`} className={tabClass}>
          Consumer groups
        </NavLink>
        <NavLink to={`${base}/live`} className={tabClass}>
          Live
        </NavLink>
      </nav>
      <Outlet />
    </div>
  );
}

export function App() {
  return (
    <Routes>
      <Route element={<Shell />}>
        <Route index element={<ClustersPage />} />
        <Route path="clusters/:clusterId" element={<ClusterLayout />}>
          <Route index element={<Navigate to="topics" replace />} />
          <Route path="topics" element={<TopicsPage />} />
          <Route path="topics/:topic" element={<TopicPage />} />
          <Route path="groups" element={<GroupsPage />} />
          <Route path="groups/:groupId" element={<GroupPage />} />
          <Route path="live" element={<LivePage />} />
        </Route>
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  );
}
