#!/usr/bin/env node
/**
 * OBSTRIX — Zero-customer-data ClamAV base snapshot builder for Vercel Sandbox.
 *
 * Creates an ephemeral Vercel Sandbox, installs ClamAV + fresh signature database via freshclam,
 * takes a reusable snapshot (ZERO customer files or credentials inside!), optionally prunes older
 * OBSTRIX ClamAV snapshots, and stops the session.
 *
 * Auth (never hardcoded or printed; prefers system-managed Vercel OIDC):
 *   VERCEL_OIDC_TOKEN              Preferred official Vercel OIDC token (e.g. via `vercel env run`)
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

async function apiRaw(method, path, body, extraQuery) {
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
    throw new Error(`${method} ${path} failed: HTTP ${res.status} (${text.slice(0, 300)})`);
  }
  return text;
}

async function apiJson(method, path, body, extraQuery) {
  const text = await apiRaw(method, path, body, extraQuery);
  return text ? JSON.parse(text) : {};
}

function parseNdjsonEvents(text) {
  const events = [];
  for (const line of String(text || "").split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    events.push(JSON.parse(trimmed));
  }
  return events;
}

async function runCommand(sessionId, script, { sudo = false } = {}) {
  const ndjson = await apiRaw(
    "POST",
    `/v2/sandboxes/sessions/${encodeURIComponent(sessionId)}/cmd`,
    { command: "sh", args: ["-c", script], sudo, wait: true }
  );
  const events = parseNdjsonEvents(ndjson);
  let cmdId = null;
  let exitCode = null;
  let durationMs = null;
  for (const ev of events) {
    const cmd = ev?.command || ev;
    if (cmd?.id) cmdId = cmd.id;
    if (typeof cmd?.exitCode === "number") exitCode = cmd.exitCode;
    if (typeof cmd?.durationMs === "number") durationMs = cmd.durationMs;
  }
  let stdout = "";
  let stderr = "";
  if (cmdId) {
    const logsText = await apiRaw(
      "GET",
      `/v2/sandboxes/sessions/${encodeURIComponent(sessionId)}/cmd/${encodeURIComponent(cmdId)}/logs`
    );
    for (const ev of parseNdjsonEvents(logsText)) {
      if (ev?.stream === "stderr") stderr += String(ev?.data || "");
      else stdout += String(ev?.data || "");
    }
  }
  return { cmdId, exitCode, durationMs, stdout, stderr };
}

const INSTALL_SCRIPT = `
set -eu
if command -v apt-get >/dev/null 2>&1; then
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  apt-get install -y --no-install-recommends clamav ca-certificates
  if ! command -v curl >/dev/null 2>&1; then
    apt-get install -y --no-install-recommends curl
  fi
  rm -rf /var/lib/apt/lists/*
elif command -v dnf >/dev/null 2>&1; then
  dnf install -y -q clamav clamav-freshclam ca-certificates || dnf install -y -q clamav clamav-update ca-certificates
  if ! command -v curl >/dev/null 2>&1; then
    dnf install -y -q --allowerasing curl
  fi
  dnf clean all
else
  echo "Unsupported package manager" >&2
  exit 1
fi
freshclam --stdout
clamscan --version
du -sh /var/lib/clamav || true
`.trim();

async function main() {
  const tStart = Date.now();
  console.log("Creating Vercel Sandbox build session (zero customer data)...");
  const createBody = {
    ...(PROJECT_ID ? { projectId: PROJECT_ID } : {}),
    resources: { vcpus: Number.isFinite(VCPUS) && VCPUS >= 1 && VCPUS <= 4 ? VCPUS : 2 },
    timeout: 600_000,
    persistent: false,
    networkPolicy: { mode: "allow-all" },
  };
  const created = await apiJson("POST", "/v2/sandboxes", createBody);
  const sessionId =
    created?.session?.id || created?.sandbox?.id || created?.sandbox?.sessionId || created?.sessionId || created?.id;
  if (!sessionId) {
    throw new Error("Sandbox create response did not include session ID.");
  }
  console.log(
    `Sandbox ready: region=${created?.sandbox?.region || "unknown"} vcpus=${created?.sandbox?.vcpus || VCPUS} memoryMiB=${created?.sandbox?.memory || "unknown"}`
  );

  let snapshotted = false;
  try {
    console.log("Installing ClamAV and updating signatures via freshclam...");
    const cmdRes = await runCommand(sessionId, INSTALL_SCRIPT, { sudo: true });
    if (cmdRes.exitCode !== 0) {
      throw new Error(
        `ClamAV install exited with code ${cmdRes.exitCode}:\nSTDOUT: ${cmdRes.stdout.slice(-600)}\nSTDERR: ${cmdRes.stderr.slice(-600)}`
      );
    }
    const outLines = cmdRes.stdout.trim().split(/\r?\n/).filter(Boolean);
    const verLine = outLines.find((l) => /^ClamAV\s+\d/.test(l)) || outLines[outLines.length - 1];
    console.log(`Install+freshclam finished in ${cmdRes.durationMs ?? "?"} ms`);
    console.log(`Verified scanner binary: ${verLine}`);
    const dbLine = outLines.find((l) => /\s\/var\/lib\/clamav\/?$/.test(l));
    if (dbLine) console.log(`Signature DB size: ${dbLine}`);

    console.log("Creating reusable snapshot (automatically terminates build session)...");
    const snapRes = await apiJson(
      "POST",
      `/v2/sandboxes/sessions/${encodeURIComponent(sessionId)}/snapshot`,
      {}
    );
    snapshotted = true;
    const snapshotId = snapRes?.snapshot?.id || snapRes?.snapshotId || snapRes?.id;
    const sizeBytes = snapRes?.snapshot?.sizeBytes ?? null;
    const expiresAt = snapRes?.snapshot?.expiresAt ?? null;
    if (!snapshotId) {
      throw new Error("Snapshot response did not include snapshot ID.");
    }

    if (PRUNE_OLD) {
      try {
        const listRes = await apiJson("GET", "/v2/sandboxes/snapshots", undefined, {
          ...(PROJECT_ID ? { project: PROJECT_ID } : {}),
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
            await apiRaw("DELETE", `/v2/sandboxes/snapshots/${encodeURIComponent(sid)}`);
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
    if (sizeBytes !== null) console.log(`SNAPSHOT_SIZE_BYTES=${sizeBytes}`);
    if (expiresAt !== null) console.log(`SNAPSHOT_EXPIRES_AT=${expiresAt}`);
    console.log(`SNAPSHOT_META=${JSON.stringify(snapRes?.snapshot || {})}`);
    console.log(`TOTAL_ELAPSED_MS=${Date.now() - tStart}`);
  } finally {
    if (!snapshotted) {
      await apiRaw("POST", `/v2/sandboxes/sessions/${encodeURIComponent(sessionId)}/stop`, {}).catch(() => {});
    }
  }
}

main().catch((err) => {
  console.error("FAILED:", err.message);
  process.exit(1);
});
