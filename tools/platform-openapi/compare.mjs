// Compares the platform operations a host describes at /openapi/v1.json with the description the React kit ships
// (eolent-react packages/api-client/openapi/platform.v1.json), so the kit works against this implementation unchanged
// (hub ADR 0014, decision 3). It compares what a client depends on: the method and path of each operationId, the Eolent
// extensions, the parameters, the request body, the response statuses, and the shape of every JSON schema (properties,
// required properties, types, formats and nullability). Descriptions and the way a schema is split into components do
// not matter; nor do the filter[...] parameters (x-eolent-filterable says the same) and problem statuses the host adds.
// Integer formats are compared as integers: int32 or int64 is a server detail, a client reads a JSON number.
//
//   node compare.mjs <reference platform.v1.json> <host openapi.json> <pending.txt> [ahead.txt]
//
// ahead.txt (optional) lists what this host describes before the reference does, one entry per line: `property:<name>`
// (a response or request property) or `filter:<name>` (an x-eolent-filterable entry). They are left out of the host's side;
// the check fails once the reference has them too, so the entry is removed when the kit's description catches up.
//
// pending.txt lists the operationIds not built yet, one per line; the check fails when one of them is described, and
// when any other reference operation is missing or differs.
import { readFileSync } from "node:fs";

const [referenceFile, hostFile, pendingFile, aheadFile] = process.argv.slice(2);
const reference = JSON.parse(readFileSync(referenceFile, "utf8"));
const host = JSON.parse(readFileSync(hostFile, "utf8"));
const pending = new Set(
  readFileSync(pendingFile, "utf8").split("\n").map((l) => l.replace(/#.*/, "").trim()).filter(Boolean),
);

const ahead = new Set(
  aheadFile ? readFileSync(aheadFile, "utf8").split("\n").map((l) => l.replace(/#.*/, "").trim()).filter(Boolean) : [],
);
const aheadProperties = new Set([...ahead].filter((a) => a.startsWith("property:")).map((a) => a.slice("property:".length)));
const aheadFilters = new Set([...ahead].filter((a) => a.startsWith("filter:")).map((a) => a.slice("filter:".length)));

const METHODS = ["get", "put", "post", "delete", "patch"];
const EXTENSIONS = ["x-eolent-permission", "x-eolent-tenancy", "x-eolent-sortable", "x-eolent-filterable", "x-eolent-searchable"];

function operations(doc) {
  const found = new Map();
  for (const [path, item] of Object.entries(doc.paths ?? {})) {
    for (const method of METHODS) {
      const op = item[method];
      if (op?.operationId) found.set(op.operationId, { method, path, op, doc });
    }
  }
  return found;
}

function resolve(doc, schema) {
  let s = schema;
  for (let i = 0; s?.$ref && i < 20; i++) s = s.$ref.replace(/^#\//, "").split("/").reduce((o, k) => o?.[k], doc);
  return s ?? {};
}

// The shape of a schema as a client sees it.
function shape(doc, schema, depth = 0) {
  const own = doc === host;
  const s = resolve(doc, schema);
  if (depth > 12) return "…";
  let types = Array.isArray(s.type) ? [...s.type] : s.type ? [s.type] : [];
  let nullable = types.includes("null") || s.nullable === true;
  let alternatives = s.oneOf ?? s.anyOf;
  if (alternatives) {
    const real = alternatives.filter((a) => resolve(doc, a).type !== "null");
    nullable ||= real.length < alternatives.length;
    if (real.length === 1) return { ...shape(doc, real[0], depth), nullable: nullable || shape(doc, real[0], depth).nullable };
  }
  types = types.filter((t) => t !== "null");
  const type = types.length === 1 ? types[0] : s.properties ? "object" : s.items ? "array" : types.join("|") || "any";
  const out = { type, nullable };
  if (s.format && type !== "object" && type !== "integer") out.format = s.format;
  if (s.enum) out.enum = [...s.enum].filter((v) => v !== null).sort();
  if (type === "object") {
    out.properties = Object.fromEntries(Object.entries(s.properties ?? {}).filter(([k]) => !(own && aheadProperties.has(k))).sort().map(([k, v]) => [k, shape(doc, v, depth + 1)]));
    out.required = [...(s.required ?? [])].filter((k) => !(own && aheadProperties.has(k))).sort();
  }
  if (type === "array") out.items = shape(doc, s.items ?? {}, depth + 1);
  return out;
}

// The filter[...] parameters a host may list restate x-eolent-filterable, which is compared on its own.
function parameters({ op, doc }) {
  return (op.parameters ?? [])
    .map((p) => resolve(doc, p))
    .filter((p) => !(p.in === "query" && p.name.startsWith("filter[")))
    .map((p) => `${p.in}:${p.name}:${shape(doc, p.schema ?? {}).type}${p.required ? ":required" : ""}`)
    .sort();
}

function body({ op, doc }) {
  const content = resolve(doc, op.requestBody)?.content ?? {};
  return Object.fromEntries(Object.entries(content).sort().map(([type, media]) => [type, shape(doc, media.schema ?? {})]));
}

function responses({ op, doc }, only) {
  return Object.fromEntries(
    Object.entries(op.responses ?? {}).sort().filter(([status]) => !only || only.has(status) || status < "400").map(([status, response]) => {
      const content = resolve(doc, response).content ?? {};
      // Problem responses are the kernel's one schema; their status is what a client depends on.
      const media = Object.fromEntries(
        Object.entries(content).sort().map(([type, m]) => [type, type === "application/problem+json" ? "Problem" : shape(doc, m.schema ?? {})]),
      );
      return [status, media];
    }),
  );
}

const differences = [];
function same(id, what, expected, actual) {
  const e = JSON.stringify(expected);
  const a = JSON.stringify(actual);
  if (e !== a) differences.push(`${id}: ${what}\n    expected ${e}\n    actual   ${a}`);
}

const expected = operations(reference);
const actual = operations(host);
let compared = 0;
for (const [id, ref] of expected) {
  const mine = actual.get(id);
  if (!mine) {
    if (!pending.has(id)) differences.push(`${id}: missing (not in pending.txt)`);
    continue;
  }
  if (pending.has(id)) differences.push(`${id}: described, so it is no longer pending; remove it from pending.txt`);
  compared++;
  same(id, "method and path", `${ref.method.toUpperCase()} ${ref.path}`, `${mine.method.toUpperCase()} ${mine.path}`);
  for (const x of EXTENSIONS) {
    const own = Array.isArray(mine.op[x]) ? mine.op[x].filter((v) => !(x === "x-eolent-filterable" && aheadFilters.has(v))) : mine.op[x];
    same(id, x, ref.op[x] ?? null, own ?? null);
  }
  same(id, "parameters", parameters(ref), parameters(mine));
  same(id, "request body", body(ref), body(mine));
  // A host may describe more problem statuses than the reference (an error it does answer); every other difference counts.
  same(id, "responses", responses(ref), responses(mine, new Set(Object.keys(ref.op.responses ?? {}))));
}
// Whether the reference describes [name] as a schema property or as a filterable name, structurally.
function referenceHas(kind, name) {
  const walk = (node) => {
    if (Array.isArray(node)) return node.some(walk);
    if (node === null || typeof node !== "object") return false;
    if (kind === "property" && node.properties && typeof node.properties === "object" && name in node.properties) return true;
    if (kind === "filter" && Array.isArray(node["x-eolent-filterable"]) && node["x-eolent-filterable"].includes(name)) return true;
    return Object.values(node).some(walk);
  };
  return walk(reference);
}
for (const a of ahead) {
  const [kind, name] = a.split(":");
  if (referenceHas(kind, name)) differences.push(`${a}: the reference has it now, so it is no longer ahead; remove it from the ahead file`);
}
for (const id of pending) if (!expected.has(id)) differences.push(`${id}: in pending.txt but not a platform operation`);

console.log(`Compared ${compared} of ${expected.size} platform operations; ${pending.size} pending.`);
if (differences.length) {
  console.log(differences.join("\n"));
  process.exit(1);
}
