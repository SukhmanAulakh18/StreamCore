// Fails the build if dist/index.html would violate the control plane's CSP
// (script-src 'self'; style-src 'self'; fonts via default-src 'self'): no inline scripts, <style> or style= attributes,
// and no fonts inlined as data: URLs in the built CSS.
import { readdirSync, readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const file = join(dirname(fileURLToPath(import.meta.url)), "..", "dist", "index.html");
const html = readFileSync(file, "utf8");
const problems = [];

for (const m of html.matchAll(/<script\b([^>]*)>/gi)) {
  if (!/\bsrc\s*=/i.test(m[1])) problems.push(`inline <script>: ${m[0]}`);
}
if (/<style\b/i.test(html)) problems.push("<style> element");
if (/\sstyle\s*=/i.test(html)) problems.push("style= attribute");
if (/\son[a-z]+\s*=/i.test(html)) problems.push("inline event handler attribute");

// default-src 'self' also covers fonts, so built CSS must not embed fonts as data: URLs.
const assets = join(dirname(file), "assets");
for (const name of readdirSync(assets).filter((n) => n.endsWith(".css"))) {
  if (/url\(\s*["']?data:font\//i.test(readFileSync(join(assets, name), "utf8"))) {
    problems.push(`data: font URL in assets/${name}`);
  }
}

if (problems.length > 0) {
  console.error(`CSP check failed for ${file}:\n  - ${problems.join("\n  - ")}`);
  process.exit(1);
}
console.log("CSP check passed: dist/index.html has no inline script, <style> or style= attribute.");
