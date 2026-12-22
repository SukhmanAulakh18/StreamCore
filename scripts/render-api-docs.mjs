// Renders a bundled OpenAPI 3.1 JSON document to a self-contained HTML reference (no JavaScript, no remote resources).
// Used by scripts/build-api-docs.sh. Redocly's build-docs was not used: its page loads its renderer from a CDN.
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname } from "node:path";

const [input, output] = process.argv.slice(2);
if (!input || !output) {
  console.error("usage: render-api-docs.mjs openapi.json out.html");
  process.exit(2);
}
const spec = JSON.parse(readFileSync(input, "utf8"));
const METHODS = ["get", "put", "post", "delete", "patch"];

const esc = (v) => String(v).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
const anchor = (v) => v.replace(/[^A-Za-z0-9]+/g, "-");
const text = (v) => (v ? `<p class="pre">${esc(v.trim())}</p>` : "");
const resolve = (node) => (node?.$ref ? node.$ref.slice(2).split("/").reduce((o, k) => o[k], spec) : node);

/** A short type: a link for named schemas, else the JSON type with its constraints. */
function type(schema) {
  if (!schema) return "";
  if (schema.$ref) {
    const name = schema.$ref.split("/").pop();
    return `<a href="#schema-${esc(name)}">${esc(name)}</a>`;
  }
  for (const key of ["allOf", "oneOf", "anyOf"]) {
    if (schema[key]) return schema[key].map(type).join(key === "allOf" ? " and " : " or ");
  }
  if (schema.type === "array") return `array of ${type(schema.items)}`;
  let out = esc([].concat(schema.type ?? "any").join(" or "));
  if (schema.format) out += ` (${esc(schema.format)})`;
  if (schema.enum) out += `: ${schema.enum.map((v) => `<code>${esc(v)}</code>`).join(", ")}`;
  if (schema.minimum !== undefined || schema.maximum !== undefined) out += esc(` [${schema.minimum ?? ""}..${schema.maximum ?? ""}]`);
  return out;
}

function fields(schema) {
  const parts = schema.allOf ?? [schema];
  return parts
    .map((part) => {
      if (part.$ref) return `<p>Everything in ${type(part)}, and:</p>`;
      if (!part.properties) return `<p>${type(part)}</p>`;
      const required = new Set(part.required ?? []);
      const rows = Object.entries(part.properties).map(
        ([name, s]) =>
          `<tr><td><code>${esc(name)}</code>${required.has(name) ? " *" : ""}</td><td>${s.properties ? fields(s) : type(s)}</td><td>${esc(s.description ?? "")}</td></tr>`,
      );
      return `<table><tr><th>Field</th><th>Type</th><th>Notes</th></tr>${rows.join("")}</table>`;
    })
    .join("");
}

const content = (body) =>
  Object.entries(body?.content ?? {})
    .map(([media, c]) => `<code>${esc(media)}</code> ${type(c.schema)}`)
    .join(", ");

function operation(path, method, op, shared) {
  const parameters = [...(shared ?? []), ...(op.parameters ?? [])].map(resolve);
  const security = (op.security ?? spec.security ?? []).flatMap((s) => Object.keys(s));
  const role = op["x-streamcore-min-role"];
  const rows = parameters.map(
    (p) => `<tr><td><code>${esc(p.name)}</code>${p.required ? " *" : ""}</td><td>${esc(p.in)}</td><td>${type(p.schema)}</td><td>${esc(p.description ?? "")}</td></tr>`,
  );
  const responses = Object.entries(op.responses ?? {}).map(([code, r]) => {
    const body = resolve(r);
    return `<tr><td>${esc(code)}</td><td>${esc(body.description ?? "")}</td><td>${content(body)}</td></tr>`;
  });
  return `<section id="${anchor(op.operationId)}">
<h3><span class="method">${method.toUpperCase()}</span> <code>${esc(path)}</code></h3>
<p><strong>${esc(op.summary ?? "")}</strong></p>${text(op.description)}
<p>Credentials: ${security.length ? security.map(esc).join(", ") : "none"}.${role ? ` Minimum role: ${esc(role)}.` : ""}</p>
${rows.length ? `<table><tr><th>Parameter</th><th>In</th><th>Type</th><th>Notes</th></tr>${rows.join("")}</table>` : ""}
${op.requestBody ? `<p>Request body: ${content(resolve(op.requestBody))}</p>` : ""}
<table><tr><th>Status</th><th>Meaning</th><th>Body</th></tr>${responses.join("")}</table>
</section>`;
}

const byTag = new Map((spec.tags ?? []).map((t) => [t.name, []]));
for (const [path, item] of Object.entries(spec.paths)) {
  for (const method of METHODS) {
    const op = item[method];
    if (!op) continue;
    const tag = op.tags?.[0] ?? "other";
    if (!byTag.has(tag)) byTag.set(tag, []);
    byTag.get(tag).push({ path, method, op, shared: item.parameters });
  }
}
const groups = [...byTag].filter(([, ops]) => ops.length);
const nav = groups
  .map(([tag, ops]) => `<h4>${esc(tag)}</h4><ul>${ops.map((o) => `<li><a href="#${anchor(o.op.operationId)}">${esc(o.op.operationId)}</a></li>`).join("")}</ul>`)
  .join("");
const main = groups.map(([tag, ops]) => `<h2>${esc(tag)}</h2>${ops.map((o) => operation(o.path, o.method, o.op, o.shared)).join("")}`).join("");
const schemes = Object.entries(spec.components?.securitySchemes ?? {})
  .map(([name, s]) => `<li><code>${esc(name)}</code>: ${esc(s.description ?? "")}</li>`)
  .join("");
const schemas = Object.entries(spec.components?.schemas ?? {})
  .map(([name, s]) => `<section id="schema-${esc(name)}"><h3>${esc(name)}</h3>${text(s.description)}${fields(s)}</section>`)
  .join("");

const html = `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${esc(spec.info.title)} ${esc(spec.info.version)}</title>
<style>
:root { color-scheme: light dark; }
body { font: 15px/1.5 system-ui, sans-serif; max-width: 60rem; margin: 0 auto; padding: 1rem; }
code { font-family: ui-monospace, monospace; overflow-wrap: anywhere; }
table { border-collapse: collapse; width: 100%; margin: .5rem 0 1rem; }
td, th { border: 1px solid GrayText; padding: .25rem .5rem; text-align: left; vertical-align: top; }
section { border-top: 1px solid GrayText; margin-top: 1.5rem; }
.method { font-weight: 700; }
.pre { white-space: pre-wrap; }
nav ul { columns: 16rem; }
</style>
</head>
<body>
<h1>${esc(spec.info.title)} <small>${esc(spec.info.version)}</small></h1>
${text(spec.info.description)}
<h2>Credentials</h2><ul>${schemes}</ul>
<nav>${nav}</nav>
${main}
<h2>Schemas</h2><p>* marks a required field.</p>${schemas}
</body>
</html>
`;
mkdirSync(dirname(output), { recursive: true });
writeFileSync(output, html);
console.log(`${output}: ${groups.reduce((n, [, ops]) => n + ops.length, 0)} operations`);
