import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ClustersPage } from "@/pages/ClustersPage";
import { json, mockFetch, problem, renderRoute } from "./helpers";

afterEach(() => vi.unstubAllGlobals());

const cluster = { id: "11111111-1111-1111-1111-111111111111", name: "local", bootstrapServers: "localhost:9092", securityProtocol: "PLAINTEXT", credentialSummary: null, isSandbox: false, createdAt: "2026-12-01T10:00:00Z", updatedAt: "2026-12-01T10:00:00Z" };
const render = () => renderRoute(<ClustersPage />, "/w/local", "/w/:ws");

describe("clusters page", () => {
  it("lists clusters", async () => {
    mockFetch(() => json({ items: [cluster], nextCursor: null }));
    render();
    expect(await screen.findByRole("link", { name: "local" })).toBeInTheDocument();
    expect(screen.getByText("localhost:9092")).toBeInTheDocument();
  });

  it("explains how to register the local cluster when empty", async () => {
    mockFetch(() => json({ items: [], nextCursor: null }));
    render();
    expect(await screen.findByText("No clusters registered yet")).toBeInTheDocument();
    expect(screen.getByText("kafka:9092")).toBeInTheDocument();
  });

  it("loads more with the cursor", async () => {
    const f = mockFetch((url) =>
      url.searchParams.get("cursor") === "c2"
        ? json({ items: [{ ...cluster, id: "2", name: "second" }], nextCursor: null })
        : json({ items: [cluster], nextCursor: "c2" }),
    );
    render();
    await userEvent.click(await screen.findByRole("button", { name: "Load more" }));
    expect(await screen.findByRole("link", { name: "second" })).toBeInTheDocument();
    expect(f.mock.calls.some((c) => String(c[0]).includes("cursor=c2"))).toBe(true);
  });

  it("shows a 422 allowlist error inline in the register dialog", async () => {
    mockFetch((url, init) =>
      init.method === "POST" && url.pathname.endsWith("/clusters")
        ? problem(422, "Host not allowed", { detail: "Host evil.internal is not on the allowlist." })
        : json({ items: [], nextCursor: null }),
    );
    render();
    await userEvent.click(await screen.findByRole("button", { name: "Register cluster" }));
    const dialog = await screen.findByRole("dialog");
    await userEvent.type(within(dialog).getByLabelText("Name"), "x");
    await userEvent.type(within(dialog).getByLabelText("Bootstrap servers"), "evil.internal:9092");
    await userEvent.click(within(dialog).getByRole("button", { name: "Register" }));
    expect(await within(dialog).findByText("Host evil.internal is not on the allowlist.")).toBeInTheDocument();
    expect(within(dialog).getByText(/must be on the control plane's allowlist/)).toBeInTheDocument();
    expect(within(dialog).getByLabelText("Bootstrap servers")).toHaveAttribute("aria-invalid", "true");
  });

  it("shows 409 on the name field and 400 field errors", async () => {
    let n = 0;
    mockFetch((url, init) => {
      if (init.method === "POST" && url.pathname.endsWith("/clusters")) {
        return n++ === 0 ? problem(409, "Conflict", { detail: "Name already used." }) : problem(400, "Validation failed", { errors: [{ field: "bootstrapServers", message: "must be host:port" }] });
      }
      return json({ items: [], nextCursor: null });
    });
    render();
    await userEvent.click(await screen.findByRole("button", { name: "Register cluster" }));
    const dialog = await screen.findByRole("dialog");
    await userEvent.type(within(dialog).getByLabelText("Name"), "x");
    await userEvent.type(within(dialog).getByLabelText("Bootstrap servers"), "y");
    await userEvent.click(within(dialog).getByRole("button", { name: "Register" }));
    expect(await within(dialog).findByText("Name already used.")).toBeInTheDocument();
    await userEvent.click(within(dialog).getByRole("button", { name: "Register" }));
    expect(await within(dialog).findByText("must be host:port")).toBeInTheDocument();
  });

  it("shows the test-connection result for a row", async () => {
    mockFetch((url, init) =>
      init.method === "POST" && url.pathname.endsWith("/test-connection")
        ? json({ ok: true, latencyMs: 42, brokerCount: 3, clusterId: "k", controllerId: 1 })
        : json({ items: [cluster], nextCursor: null }),
    );
    render();
    await userEvent.click(await screen.findByRole("button", { name: "Test connection for local" }));
    await waitFor(() => expect(screen.getByText(/42 ms/)).toBeInTheDocument());
    expect(screen.getByText(/brokers/)).toBeInTheDocument();
  });

  it("shows the error when a connection test fails", async () => {
    mockFetch((_url, init) =>
      init.method === "POST" ? json({ ok: false, latencyMs: 5000, error: "Timed out" }) : json({ items: [cluster], nextCursor: null }),
    );
    render();
    await userEvent.click(await screen.findByRole("button", { name: "Test connection for local" }));
    expect(await screen.findByText(/could not reach the cluster at/)).toBeInTheDocument();
  });

  it("asks for confirmation before deleting", async () => {
    const f = mockFetch((_u, init) => (init.method === "DELETE" ? json(null, 204) : json({ items: [cluster], nextCursor: null })));
    render();
    await userEvent.click(await screen.findByRole("button", { name: "Delete local" }));
    expect(f.mock.calls.some((c) => (c[1] as RequestInit | undefined)?.method === "DELETE")).toBe(false);
    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent("Planned or approved replays from or into it are cancelled");
    await userEvent.click(within(dialog).getByRole("button", { name: "Delete" }));
    await waitFor(() => expect(f.mock.calls.some((c) => (c[1] as RequestInit | undefined)?.method === "DELETE")).toBe(true));
  });
});

describe("cluster credentials", () => {
  const secured = { ...cluster, securityProtocol: "SASL_SSL", credentialSummary: { saslMechanism: "SCRAM-SHA-512", saslUsername: "svc", tlsCa: true, tlsClientCert: false } };
  const patchCalls = (f: ReturnType<typeof mockFetch>) => f.mock.calls.filter((c) => (c[1] as RequestInit | undefined)?.method === "PATCH");
  const patchBody = (f: ReturnType<typeof mockFetch>) => JSON.parse(String((patchCalls(f)[0]![1] as RequestInit).body)) as Record<string, unknown>;
  const edit = async () => {
    await userEvent.click(await screen.findByRole("button", { name: "Edit local" }));
    return screen.findByRole("dialog");
  };
  const handler = (extra?: (url: URL, init: RequestInit) => Response | undefined) => (url: URL, init: RequestInit) =>
    extra?.(url, init) ?? (init.method === "PATCH" ? json(secured) : json({ items: [secured], nextCursor: null }));

  it("shows the summary, never prefills secrets, and marks secret inputs", async () => {
    mockFetch(handler());
    render();
    const dialog = await edit();
    expect(within(dialog).getByText(/SASL SCRAM-SHA-512 as user svc, custom CA/)).toBeInTheDocument();
    expect(within(dialog).queryByLabelText("SASL password")).toBeNull();
    await userEvent.click(within(dialog).getByRole("button", { name: "Replace credentials" }));
    const pw = within(dialog).getByLabelText("SASL password");
    expect(pw).toHaveValue("");
    expect(pw).toHaveAttribute("type", "password");
    expect(pw).toHaveAttribute("autocomplete", "off");
    expect(within(dialog).getByLabelText("Client key password")).toHaveAttribute("type", "password");
    expect(within(dialog).getByLabelText("CA certificates (PEM)")).toHaveValue("");
  });

  it("PATCHes only the changed fields and leaves credentials alone by default", async () => {
    const f = mockFetch(handler());
    render();
    const dialog = await edit();
    const name = within(dialog).getByLabelText("Name");
    await userEvent.clear(name);
    await userEvent.type(name, "renamed");
    await userEvent.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(patchCalls(f)).toHaveLength(1));
    expect(patchBody(f)).toEqual({ name: "renamed" });
  });

  it("replace sends credentials; remove sends clearCredentials", async () => {
    const f = mockFetch(handler());
    render();
    let dialog = await edit();
    await userEvent.click(within(dialog).getByRole("button", { name: "Replace credentials" }));
    await userEvent.type(within(dialog).getByLabelText("SASL username"), "new-user");
    await userEvent.type(within(dialog).getByLabelText("SASL password"), "s3cret");
    await userEvent.type(within(dialog).getByLabelText("CA certificates (PEM)"), "PEMDATA");
    await userEvent.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(patchCalls(f)).toHaveLength(1));
    expect(patchBody(f)).toEqual({ credentials: { sasl: { mechanism: "SCRAM-SHA-512", username: "new-user", password: "s3cret" }, tls: { caPem: "PEMDATA" } } });
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());

    dialog = await edit();
    // Reopening starts clean: secrets were dropped with the dialog.
    expect(within(dialog).queryByLabelText("SASL password")).toBeNull();
    await userEvent.click(within(dialog).getByRole("button", { name: "Remove credentials" }));
    await userEvent.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(patchCalls(f)).toHaveLength(2));
    expect(JSON.parse(String((patchCalls(f)[1]![1] as RequestInit).body))).toEqual({ clearCredentials: true });
  });

  it("creates with a protocol and credentials, and shows the backend's 400 inline", async () => {
    const f = mockFetch((url, init) =>
      init.method === "POST" && url.pathname.endsWith("/clusters") ? problem(400, "Validation failed", { detail: "Credentials are not supported yet." }) : json({ items: [], nextCursor: null }),
    );
    render();
    await userEvent.click(await screen.findByRole("button", { name: "Register cluster" }));
    const dialog = await screen.findByRole("dialog");
    await userEvent.type(within(dialog).getByLabelText("Name"), "sec");
    await userEvent.type(within(dialog).getByLabelText("Bootstrap servers"), "k:9093");
    expect(within(dialog).queryByLabelText("SASL username")).toBeNull();
    await userEvent.selectOptions(within(dialog).getByLabelText("Security protocol"), "SASL_SSL");
    await userEvent.type(within(dialog).getByLabelText("SASL username"), "u");
    await userEvent.type(within(dialog).getByLabelText("SASL password"), "p");
    expect(within(dialog).getByLabelText("Client certificate (PEM)")).toBeInTheDocument();
    await userEvent.click(within(dialog).getByRole("button", { name: "Register" }));
    expect(await within(dialog).findByText(/Credentials are not supported yet/)).toBeInTheDocument();
    const post = f.mock.calls.find((c) => (c[1] as RequestInit | undefined)?.method === "POST")!;
    expect(JSON.parse(String((post[1] as RequestInit).body))).toEqual({
      name: "sec",
      bootstrapServers: "k:9093",
      securityProtocol: "SASL_SSL",
      credentials: { sasl: { mechanism: "SCRAM-SHA-512", username: "u", password: "p" } },
    });
  });
});
