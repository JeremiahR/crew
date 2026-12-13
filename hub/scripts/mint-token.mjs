#!/usr/bin/env node
import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import path from "node:path";
import { fileURLToPath } from "node:url";

function usage() {
  console.error(
    [
      "Usage: node scripts/mint-token.mjs <email> [--label <label>] [--execute-local | --execute-remote]",
      "",
      "Generates a random 32-byte bearer token, hashes it with SHA-256, and prints",
      "the SQL (and wrangler commands) to create the account and token in D1.",
    ].join("\n"),
  );
  process.exit(1);
}

const args = process.argv.slice(2);
if (args.length === 0 || args.includes("-h") || args.includes("--help")) {
  usage();
}

let email = "";
let label = "bootstrap";
let executeMode = null;

for (let i = 0; i < args.length; i++) {
  const arg = args[i];
  if (arg === "--label") {
    const next = args[++i];
    if (next === undefined) usage();
    label = next.trim();
  } else if (arg === "--execute-local") {
    executeMode = "--local";
  } else if (arg === "--execute-remote") {
    executeMode = "--remote";
  } else if (arg.startsWith("-")) {
    console.error(`Unknown option: ${arg}`);
    usage();
  } else if (!email) {
    email = arg.trim().toLowerCase();
  } else {
    console.error(`Unexpected argument: ${arg}`);
    usage();
  }
}

if (!email || !email.includes("@")) {
  console.error("Error: please provide a valid email address.");
  usage();
}

if (label.length > 256) {
  console.error("Error: --label must be at most 256 characters.");
  process.exit(1);
}

function sqlQuote(value) {
  return `'${value.replace(/'/g, "''")}'`;
}

const token = crypto.randomBytes(32).toString("base64url");
const tokenHash = crypto.createHash("sha256").update(token).digest("hex");
const now = Math.floor(Date.now() / 1000);

const sql = [
  `INSERT OR IGNORE INTO accounts (email, version, directory_json, updated_at) VALUES (${sqlQuote(email)}, 0, '{"computers":[]}', ${now});`,
  `INSERT INTO tokens (token_hash, email, label, created_at, last_used_at) VALUES (${sqlQuote(tokenHash)}, ${sqlQuote(email)}, ${sqlQuote(label)}, ${now}, NULL);`,
].join(" ");

if (executeMode) {
  const scriptDir = path.dirname(fileURLToPath(import.meta.url));
  const hubDir = path.resolve(scriptDir, "..");
  execFileSync(
    "npx",
    ["wrangler", "d1", "execute", "DB", executeMode, "--command", sql],
    { cwd: hubDir, stdio: "inherit" },
  );
  console.log("");
}

console.log(`Email:       ${email}`);
console.log(`Label:       ${label}`);
console.log(`Token:       ${token}`);
console.log(`Token Hash:  ${tokenHash}`);
console.log("");
console.log("Save the Token above now — only its SHA-256 hash is stored in D1.");

if (!executeMode) {
  console.log("");
  console.log("SQL:");
  console.log(sql);
  console.log("");
  console.log("Run locally:");
  console.log(`npx wrangler d1 execute DB --local --command ${JSON.stringify(sql)}`);
  console.log("");
  console.log("Run remotely:");
  console.log(`npx wrangler d1 execute DB --remote --command ${JSON.stringify(sql)}`);
}
