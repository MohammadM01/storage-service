#!/usr/bin/env node
/**
 * OBSTRIX — Zero-customer-data ClamAV base snapshot builder for Vercel Sandbox.
 *
 * Creates an ephemeral Vercel Sandbox, installs ClamAV + fresh signature database via freshclam,
 * takes a reusable snapshot (ZERO customer files or credentials inside!), optionally prunes older
 * OBSTRIX ClamAV snapshots, and stops the session.
 *
 * Auth (never hardcoded or printed; prefers system-managed Vercel OIDC):
 *   VERCEL_OIDC_TOKEN              Preferred official Vercel OIDC token (e.g. from `vercel env pull`)
 *   OBSTRIX_SANDBOX_TOKEN          Fallback Vercel Access Token with Sandbox permissions
 * Optional env vars:
 *   OBSTRIX_SANDBOX_API_BASE_URL   API base URL (default: https://api.vercel.com)
 *   OBSTRIX_SANDBOX_TEAM_ID        Vercel team ID (if scoped to a team)
 *   OBSTRIX_SANDBOX_PROJECT_ID     Vercel project ID (optional with project-scoped OIDC)
 *   OBSTRIX_SANDBOX_SNAPSHOT_NAME  Snapshot name prefix (default: obstrix-clamav)
 *   OBSTRIX_SANDBOX_VCPUS          vCPUs during build (default: 2)
 */

const API_BASE = (process.env.OBSTRIX_SANDBOX_API_BASE_URL || "https://api.vercel.com").replace(/\/+$/, "");
const TOKEN = (process.env.VERCEL_OIDC_TOKEN || process.env.OBSTRIX_SANDBOX_TOKEN || "").trim();
const TEAM_ID = (process.env.OBSTRIX_SANDBOX_TEAM_ID || "").trim();
const PROJECT_ID = (process.env.OBSTRIX_SANDBOX_PROJECT_ID || "").trim();
const SNAPSHOT_PREFIX = (process.env.OBSTRIX_SANDBOX_SNAPSHOT_NAME || "obstrix-clamav").trim();
const VCPUS = Number.parseInt(process.env.OBSTRIX_SANDBOX_VCPUS || "2", 10);
const PRUNE_OLD = process.argv.includes("--prune-old");

if (!TOKEN) {
  console.error("ERROR: VERCEL_OIDC_TOKEN or OBSTRIX_SANDBOX_TOKEN is required.");
  process.exit(1);
}

function buildUrl(path, extraQuery = {}) {
  const u = new URL(API_BASE + path);
  if (TEAM_ID) u.searchParams.set("teamId", TEAM_ID);
  for (const [k, v] of Object.entries(extraQuery)) {
    if (v) u.searchParams.set(k, v);
  }
  return u.toString();
}

async function api(method, path, body, extraQuery) {
  const res = await fetch(buildUrl(path, extraQuery), {
    method,
    headers: {
      Authorization: `Bearer ${TOKEN}`,
      Accept: "application/json",
      ...(body ? { "Content-Type": "application/json" } : {}),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
  const text = await res.text();
  if (!res.ok) {
    throw new Error(`${method} ${path} failed: HTTP ${res.status} (${text.slice(0, 200)})`);
  }
  return text ? JSON.parse(text) : {};
}

const INSTALL_SCRIPT = `
set -eu
if command -v apt-get >/dev/null 2>&1; then
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  apt-get install -y --no-install-recommends clamav curl ca-certificates
  rm -rf /var/lib/apt/lists/*
elif command -v dnf >/dev/null 2>&1; then
  dnf install -y -q clamav clamav-update curl ca-certificates
  dnf clean all
else
  echo "Unsupported package manager" >&2
  exit 1
fi
freshclam --stdout || true
clamscan --version
`.trim();

async function main() {
  console.log("Creating Vercel Sandbox build session (zero customer data)...");
  const createBody = {
    resources: { vcpus: Number.isFinite(VCPUS) && VCPUS >= 1 && VCPUS <= 4 ? VCPUS : 2 },
    timeout: 600_000,
    persistent: false,
    networkPolicy: { mode: "allow-all" },
  };
  const created = await api("POST", "/v2/sandboxes", createBody, PROJECT_ID ? { projectId: PROJECT_ID } : {});
  const sessionId =
    created?.sandbox?.id || created?.sandbox?.sessionId || created?.session?.id || created?.sessionId || created?.id;
  if (!sessionId) {
    throw new Error("Sandbox create response did not include session ID.");
  }

  let snapshotted = false;
  try {
    console.log("Installing ClamAV and updating signatures via freshclam...");
    const cmdRes = await api(
      "POST",
      `/v2/sandboxes/sessions/${encodeURIComponent(sessionId)}/cmd`,
      { cmd: "sh", args: ["-c", INSTALL_SCRIPT], sudo: true, wait: true },
      { wait: "true" }
    );
    const exitCode = cmdRes?.command?.exitCode ?? cmdRes?.exitCode;
    if (exitCode !== 0) {
      const errOut = cmdRes?.command?.stderr || cmdRes?.stderr || "";
      throw new Error(`ClamAV install exited with code ${exitCode}: ${String(errOut).slice(0, 400)}`);
    }
    const verOut = String(cmdRes?.command?.stdout || cmdRes?.stdout || "").trim().split("\n").pop();
    console.log(`Verified scanner binary: ${verOut}`);

    const stamp = new Date().toISOString().replace(/[-:TZ.]/g, "").slice(0, 14);
    const snapshotName = `${SNAPSHOT_PREFIX}-${stamp}`;
    console.log(`Creating reusable snapshot "${snapshotName}" (automatically terminates build session)...`);
    const snapRes = await api(
      "POST",
      `/v2/sandboxes/sessions/${encodeURIComponent(sessionId)}/snapshot`,
      { name: snapshotName }
    );
    snapshotted = true;
    const snapshotId = snapRes?.snapshot?.id || snapRes?.snapshotId || snapRes?.id;
    if (!snapshotId) {
      throw new Error("Snapshot response did not include snapshot ID.");
    }

    if (PRUNE_OLD) {
      try {
        const listRes = await api("GET", "/v2/sandboxes/snapshots", undefined, {
          ...(PROJECT_ID ? { projectId: PROJECT_ID } : {}),
          sortOrder: "desc",
          limit: "20",
        });
        const snapshots = Array.isArray(listRes?.snapshots) ? listRes.snapshots : [];
        const prefix = `${SNAPSHOT_PREFIX}-`;
        let pruned = 0;
        for (const s of snapshots) {
          const sid = s?.id;
          const sname = String(s?.name || "");
          if (sid && sid !== snapshotId && sname.startsWith(prefix)) {
            await api("DELETE", `/v2/sandboxes/snapshots/${encodeURIComponent(sid)}`);
            pruned++;
          }
        }
        console.log(`Pruned ${pruned} superseded "${prefix}*" snapshot(s).`);
      } catch (err) {
        console.warn(`Warning: old snapshot cleanup skipped (${err.message}).`);
      }
    }

    console.log("\nSUCCESS! Base snapshot created (zero customer data):");
    console.log(`OBSTRIX_SANDBOX_SNAPSHOT_ID=${snapshotId}`);
    console.log(`OBSTRIX_SANDBOX_SNAPSHOT_NAME=${SNAPSHOT_PREFIX}`);
    console.log("Set MALWARE_SCAN_PROVIDER=vercel-sandbox and test one real upload before setting MALWARE_SCAN_RESTRICTED_MODE=false.");
  } finally {
    if (!snapshotted) {
      await api("POST", `/v2/sandboxes/sessions/${encodeURIComponent(sessionId)}/stop`, {}).catch(() => {});
    }
  }
}

main().catch((err) => {
  console.error("FAILED:", err.message);
  process.exit(1);
});
