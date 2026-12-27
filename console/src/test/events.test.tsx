import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { EventPage, KafkaEvent, Payload } from "@/api/types";
import { EventBrowser } from "@/components/EventBrowser";
import { json, mockFetch, renderRoute } from "./helpers";

afterEach(() => {
  vi.unstubAllGlobals();
  delete (window as unknown as Record<string, unknown>).__xss;
});

const parts = [{ partition: 0, leader: 1, replicas: [1], inSyncReplicas: [1], startOffset: 0, endOffset: 100 }];
const pl = (text: string, extra: Partial<Payload> = {}): Payload => ({ encoding: "utf8", text, sizeBytes: text.length, truncated: false, redacted: false, ...extra });
const ev = (offset: number, value: Payload | null, key: Payload | null = pl("k" + offset)): KafkaEvent => ({
  partition: 0, offset, timestamp: "2026-12-01T10:00:00Z", key, value, headers: [{ key: "trace", value: pl("abc") }], dlq: null, redacted: false,
});
const page = (items: KafkaEvent[], extra: Partial<EventPage> = {}): EventPage => ({
  items, partition: 0, startOffset: 0, endOffset: 100, nextOffset: null, scanned: items.length, scanLimitReached: false, ...extra,
});

const show = () => renderRoute(<EventBrowser ws="local" clusterId="c1" topic="orders" partitions={parts} />, "/", "/");

describe("event browser", () => {
  it("renders badges and opens a details dialog with pretty JSON", async () => {
    mockFetch(() =>
      json(page([ev(5, pl('{"a":1,"password":"[REDACTED]"}', { encoding: "json", redacted: true, truncated: true }), null), ev(6, pl("AAEC", { encoding: "base64" }))])),
    );
    show();
    await userEvent.click(screen.getByRole("button", { name: "Browse" }));
    expect(await screen.findByText("truncated")).toBeInTheDocument();
    expect(screen.getByText("redacted")).toBeInTheDocument();
    expect(screen.getByText("base64")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Open event at offset 6" }));
    const dlg = await screen.findByRole("dialog");
    expect(within(dlg).getByText("trace")).toBeInTheDocument();
    expect(within(dlg).getByText("AAEC")).toBeInTheDocument();
  });

  it("pretty-prints complete JSON values", async () => {
    mockFetch(() => json(page([ev(1, pl('{"a":1}', { encoding: "json" }))])));
    show();
    await userEvent.click(screen.getByRole("button", { name: "Browse" }));
    await userEvent.click(await screen.findByRole("button", { name: "Open event at offset 1" }));
    const dlg = await screen.findByRole("dialog");
    expect(within(dlg).getByText((_c, el) => el?.tagName === "PRE" && el.textContent === '{\n  "a": 1\n}')).toBeInTheDocument();
  });

  it("sends the filter, and Next page uses nextOffset as fromOffset", async () => {
    const f = mockFetch((url) =>
      url.searchParams.get("fromOffset") === "50" ? json(page([ev(50, pl("second")),], { nextOffset: null })) : json(page([ev(0, pl("first"))], { nextOffset: 50, scanLimitReached: true, scanned: 10000 })),
    );
    show();
    await userEvent.type(screen.getByLabelText(/Filter/), "needle");
    await userEvent.click(screen.getByRole("button", { name: "Browse" }));
    expect(await screen.findByText("first")).toBeInTheDocument();
    expect(screen.getByText(/Scan limit reached/)).toBeInTheDocument();
    const first = new URL(String(f.mock.calls[0]![0]), "http://x");
    expect(first.searchParams.get("filter")).toBe("needle");
    expect(first.searchParams.get("partition")).toBe("0");
    await userEvent.click(screen.getByRole("button", { name: "Next page" }));
    expect(await screen.findByText("second")).toBeInTheDocument();
    const second = new URL(String(f.mock.calls[1]![0]), "http://x");
    expect(second.searchParams.get("fromOffset")).toBe("50");
    expect(second.searchParams.get("filter")).toBe("needle");
    expect(screen.getByText("End of partition reached.")).toBeInTheDocument();
  });

  it("sends fromEnd for the newest-N mode", async () => {
    const f = mockFetch(() => json(page([])));
    show();
    await userEvent.click(screen.getByLabelText("Newest N"));
    await userEvent.click(screen.getByRole("button", { name: "Browse" }));
    await screen.findByText("No events in this page");
    expect(new URL(String(f.mock.calls[0]![0]), "http://x").searchParams.get("fromEnd")).toBe("50");
  });

  // T-6: payloads are text, never markup.
  it("renders hostile payloads as literal text and never executes them", async () => {
    const img = '<img src=x onerror="window.__xss=1">';
    const script = "<script>window.__xss=1</script>";
    mockFetch(() => json(page([ev(1, pl(img), pl(script)), ev(2, pl(script), pl(img))])));
    const { container } = show();
    await userEvent.click(screen.getByRole("button", { name: "Browse" }));
    expect((await screen.findAllByText(img)).length).toBeGreaterThan(0);
    expect(screen.getAllByText(script).length).toBeGreaterThan(0);
    await userEvent.click(screen.getByRole("button", { name: "Open event at offset 1" }));
    await screen.findByRole("dialog");
    expect(document.body.querySelector("img")).toBeNull();
    expect(document.body.querySelector("script")).toBeNull();
    expect(container.querySelector("[onerror]")).toBeNull();
    expect((window as unknown as Record<string, unknown>).__xss).toBeUndefined();
  });
});
