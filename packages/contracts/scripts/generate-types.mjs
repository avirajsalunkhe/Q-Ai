// Generates src/generated/contracts.ts from schemas/v1/*.schema.json.
// The JSON Schemas are the source of truth; the generated file is git-ignored and rebuilt on every build.
import { compile } from "json-schema-to-typescript";
import { mkdir, readdir, readFile, writeFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import path from "node:path";

const here = path.dirname(fileURLToPath(import.meta.url));
const schemaDir = path.resolve(here, "../schemas/v1");
const outFile = path.resolve(here, "../src/generated/contracts.ts");
const ID_PREFIX = "https://contracts.q-ai.internal/v1/";

const files = (await readdir(schemaDir))
  .filter((f) => f.endsWith(".schema.json"))
  .sort();

// One synthetic root that references every top-level schema and every named $def,
// so all types are emitted once into a single module without duplicates.
const properties = {};
for (const file of files) {
  const schema = JSON.parse(await readFile(path.join(schemaDir, file), "utf8"));
  if (!schema.$id?.startsWith(ID_PREFIX)) {
    throw new Error(`${file}: $id must start with ${ID_PREFIX}`);
  }
  if (schema.type) properties[schema.title] = { $ref: file };
  for (const def of Object.keys(schema.$defs ?? {})) {
    properties[def] = { $ref: `${file}#/$defs/${def}` };
  }
}

// Resolve $id-based URLs to the local files so generation never touches the network.
const localResolver = {
  order: 1,
  canRead: (file) => file.url.startsWith(ID_PREFIX),
  read: (file) =>
    readFile(
      path.join(schemaDir, file.url.slice(ID_PREFIX.length).split("#")[0]),
      "utf8",
    ),
};

const ts = await compile(
  {
    title: "QaiContractsV1",
    type: "object",
    additionalProperties: false,
    properties,
  },
  "QaiContractsV1",
  {
    cwd: schemaDir,
    declareExternallyReferenced: true,
    // Schemas state additionalProperties explicitly where it matters; free-form objects
    // (payload, result, details) must stay index signatures, not {}.
    unreachableDefinitions: false,
    bannerComment:
      "/* eslint-disable */\n// GENERATED from packages/contracts/schemas/v1 by scripts/generate-types.mjs. DO NOT EDIT.",
    $refOptions: { resolve: { qai: localResolver, http: false } },
  },
);

await mkdir(path.dirname(outFile), { recursive: true });
await writeFile(outFile, ts, "utf8");
console.log(
  `generated ${path.relative(process.cwd(), outFile)} from ${files.length} schemas`,
);
