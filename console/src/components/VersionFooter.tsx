import { useQuery } from "@tanstack/react-query";
import { api } from "@/api/client";

/** The control plane's release version, so that a bug report can name it (ADR-0025). Nothing until it answers. */
export function VersionFooter() {
  const health = useQuery({ queryKey: ["health"], queryFn: api.health, staleTime: Infinity, retry: false });
  const version = health.data?.version;
  return version ? (
    <footer className="num px-4 py-4 text-center text-xs text-muted">
      StreamCore {version} ·{" "}
      <a className="underline" href="/openapi.yaml" target="_blank" rel="noreferrer">
        API reference (OpenAPI)
      </a>
    </footer>
  ) : null;
}
