import { screen } from "@testing-library/react";
import { expect, it } from "vitest";
import { json, mockFetch, problem, renderApp } from "./helpers";

it("shows the control plane's version in the footer", async () => {
  mockFetch((url) => (url.pathname === "/health/live" ? json({ status: "UP", version: "0.1.0" }) : problem(401, "Unauthorized")));
  renderApp("/login");
  expect(await screen.findByRole("contentinfo")).toHaveTextContent("StreamCore 0.1.0");
  expect(screen.getByRole("link", { name: "API reference (OpenAPI)" })).toHaveAttribute("href", "/openapi.yaml");
});
