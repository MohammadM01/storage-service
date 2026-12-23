# Capacity Estimation — OBSTRIX

> **Document Status:** Engineering Estimation Baseline (**Planning Assumptions — Not Measured Production Performance**)
> **Requirements Input:** [docs/01-requirements.md](01-requirements.md) (Approved Requirements Baseline — unchanged)
> **Unit Convention:** Binary units (`MiB`, `GiB`, `TiB`) for storage, RAM, and `MiB/s`. Decimal units (`GB`, `TB`, `Mbps`) for ISP/cloud billing and network rates (`1 MiB = 1,048,576 bytes = 8,388,608 bits`; `1 MiB/s = 8.388608 Mbps`; `1 TB = 10¹² bytes`; `1 GB = 10⁹ bytes`).

---

## 1. Workload Scenarios & Unified Assumptions

| Parameter | Scenario A — Portfolio | Scenario B — Interview-Scale | Basis |
| --- | ---: | ---: | --- |
| Registered users | `100` | `100,000` | Provided scenario |
| Daily active users (`DAU`) | `20` | `10,000` | Provided scenario |
| Uploads / DAU / day *(new files + new versions)* | `3` | `3` | Provided scenario |
| Downloads / DAU / day | `10` | `10` | Provided scenario |
| Avg file / version size *(equal unless stated)* | `5 MiB` | `5 MiB` | Provided scenario |
| Default user quota | `2 GiB` | `2 GiB` | From `docs/01-requirements.md` |
| Peak traffic multiplier | `5×` | `5×` | Provided scenario |
| Seconds per day | `86,400` | `86,400` | Exact (`24 × 3,600`) |

**Unified Behavioral Model (1-to-1 Between Stored Bytes and DB Version Rows):**
- **Upload byte composition:** `98%` simple uploads (`~3 MiB`, `1` req) and `2%` multipart uploads (`~100 MiB` at `8 MiB` chunk → `⌈100/8⌉ = 13` parts + `1` init + `1` complete = `15` reqs).
  - Weighted size: `0.98 × 3 + 0.02 × 100 = 4.94 MiB ≈ 5 MiB`.
  - Byte share: **`59.51%`** simple (`2.94 / 4.94`) and **`40.49%`** multipart (`2.00 / 4.94`).
- **1-year fate of completed uploads (`100%` mutually exclusive):**
  - **`50%`** active current versions (`1` per retained active logical file).
  - **`10%`** historical retained uploaded versions *(subtotal retained uploads = **`60%`**)*.
  - **`30%`** soft-deleted (held `7 days` in recycle bin before purge).
  - **`10%`** pruned older versions exceeding the `5`-version cap (removed via async cleanup).
- **Restore-generated versions (separate server-side copies, zero client ingress):** **`2%`** of annual upload count/bytes created as new versions; **`60%`** retained (**`1.2%`** of annual uploads).
- **Transient storage snapshots (mutually exclusive):**
  - Incomplete multipart uploads (abandoned before completion): `5%` of daily incoming (`24h` expiry).
  - Pending physical cleanup queue (retrying/queued deletions): `5%` of daily incoming.
- **Metadata HTTP overhead:** `15` non-transfer HTTP requests per DAU/day.
- **Streaming memory budget:** `~4 MiB` per active stream (buffer + HTTP/TLS/SDK/digest overhead — not zero).
- **Equal version size assumption:** Every version (active, historical, restore, recycle bin, pending cleanup) averages **`5 MiB`**. A skewed distribution (e.g., large MP4 updates vs. tiny text versions) would decouple row counts from byte totals.
- **User skew caveat:** Registered users are **not** assumed equally active or guaranteed to stay under `2 GiB` individually just because the overall average is low. Dormant accounts hold near `0` bytes while active/power users can hit the `2 GiB` cap independently — per-user quota enforcement remains mandatory.

---

## 2. Traffic Estimation

- $\text{Daily Ops} = \text{DAU} \times \text{Ops per DAU}$, $\;\text{Avg RPS} = \text{Daily Ops} / 86{,}400$, $\;\text{Peak RPS} = \text{Avg RPS} \times 5$
- $\text{Read:Write Ratio} = 10 / 3 \approx 3.33 : 1$

| Metric | Scenario A (Portfolio) | Scenario B (Interview-Scale) |
| --- | ---: | ---: |
| Daily uploads (logical: new files + new versions) | `60` | `30,000` |
| Daily downloads (logical) | `200` | `100,000` |
| Total daily file operations | `260` | `130,000` |
| Avg upload / download / combined ops/sec | `0.00069` / `0.00231` / `0.00301` | `0.34722` / `1.15741` / `1.50463` |
| Peak upload / download / combined ops/sec (`5×`) | `0.00347` / `0.01157` / `0.01505` | `1.73611` / `5.78704` / `7.52315` |
| Multipart uploads / day (`2%`) | `1.2` | `600` |
| Upload HTTP reqs / day (`98%×1 + 2%×15`) | `77` | `38,400` |
| Metadata HTTP reqs / day (`DAU × 15`) | `300` | `150,000` |
| Total HTTP reqs / day (upload + download + meta) | `577` | `288,400` |
| Avg / Peak HTTP RPS (`5×`) | `0.0067` / **`0.0334`** | `3.3380` / **`16.690`** |

---

## 3. Reconciled Object Storage & Version Model (1-Year Snapshot)

| Category | Scen. A Versions | Scen. A Storage | Scen. B Versions | Scen. B Storage |
| --- | ---: | ---: | ---: | ---: |
| Annual incoming uploads *(reference)* | `21,900` | `106.93 GiB` | `10,950,000` | `53,466.80 GiB` (`52.21 TiB`) |
| Max logical quota ceiling (`reg × 2 GiB`) | — | `200.00 GiB` | — | `195.31 TiB` |
| **1. Active retained versions (`50%` of uploads)** | `10,950` | `53.47 GiB` | `5,475,000` | `26,733.40 GiB` (`26.11 TiB`) |
| **2. Historical retained uploaded (`10%` of uploads)** | `2,190` | `10.69 GiB` | `1,095,000` | `5,346.68 GiB` (`5.22 TiB`) |
| *Subtotal: retained uploaded versions (`60%`)* | *`13,140`* | *`64.16 GiB`* | *`6,570,000`* | *`32,080.08 GiB` (`31.33 TiB`)* |
| **3. Restore-generated versions (`2% × 60%`)** | `263` | `1.28 GiB` | `131,400` | `641.60 GiB` (`0.63 TiB`) |
| ***Total retained versions (active + hist + restore)*** | ***`13,403`*** | ***`65.44 GiB`*** | ***`6,701,400`*** | ***`32,721.68 GiB` (`31.95 TiB`)*** |
| **4. Recycle bin (`30% × daily × 7d`)** | `126` | `0.62 GiB` | `63,000` | `307.62 GiB` |
| **5. Pending physical cleanup (`5% × daily`)** | `3` | `0.015 GiB` | `1,500` | `7.324 GiB` |
| **6. Incomplete multipart (`5% × daily`, in sessions)** | *`3` equiv.* | `0.015 GiB` | *`1,500` equiv.* | `7.324 GiB` |
| **Total physical storage (`1×` single-node)** | **`13,532` DB rows** | **`66.09 GiB`** | **`6,765,900` DB rows** | **`33,043.95 GiB` (`32.27 TiB`)** |
| **Hypothetical `3×` replicated physical** | — | `198.27 GiB` | — | **`96.81 TiB`** |

- **Derived average retained versions per active logical file:** `13,403 / 10,950 = 6,701,400 / 5,475,000 =` **`1.224`** *(derived directly from the model — not assumed independently)*.
- **Mean retained bytes across registered users:** `~670 MiB/reg` (Scen. A) and `~335 MiB/reg` (Scen. B) — averages only, **not** guarantees about individual user usage.
- *Incomplete multipart objects live in `upload_sessions`/`multipart_parts`, not in `file_versions`.*

---

## 4. Database Metadata Estimation (PostgreSQL — Planning Only)

> Not a database schema. Index/bloat multipliers are heuristic planning ranges, not measured PostgreSQL facts.

| Table / Entity | Approx. Bytes / Row | Scen. A Rows | Scen. A Raw | Scen. B Rows | Scen. B Raw |
| --- | ---: | ---: | ---: | ---: | ---: |
| Users | `300 B` | `100` | `0.03 MiB` | `100,000` | `28.61 MiB` |
| Active logical files (`= active versions`) | `350 B` | `10,950` | `3.65 MiB` | `5,475,000` | `1,827.47 MiB` |
| Recycle bin logical files (`rbVer / 1.224`) | `350 B` | `103` | `0.03 MiB` | `51,471` | `17.18 MiB` |
| File versions *(active + hist + restore + rb + cleanup)* | `400 B` | `13,532` | `5.16 MiB` | `6,765,900` | `2,580.99 MiB` |
| Upload sessions (`30d` retained) | `300 B` | `1,800` | `0.52 MiB` | `900,000` | `257.49 MiB` |
| Multipart part records (`7d`) | `180 B` | `109` | `0.02 MiB` | `54,600` | `9.37 MiB` |
| Sharing links (`20%` of active files) | `250 B` | `2,190` | `0.52 MiB` | `1,095,000` | `261.07 MiB` |
| Quota reservations (`30d`) | `200 B` | `1,800` | `0.34 MiB` | `900,000` | `171.66 MiB` |
| **Raw table data subtotal** | — | — | **`10.28 MiB`** | — | **`5,153.85 MiB` (`5.03 GiB`)** |
| Optional purged audit tombstones (`30d × 40%` daily) | `180 B` | `720` | `+0.12 MiB` | `360,000` | `+61.80 MiB` |
| Planning range w/ indexes (`1.5×–2.0×`, excl. audit) | — | — | `15.4–20.6 MiB` | — | **`7.55–10.07 GiB`** |
| Upper bound w/ `+30%` bloat/WAL headroom | — | — | **`26.73 MiB`** (`0.026 GiB`) | — | **`13.09 GiB`** |

---

## 5. Bandwidth & Network Architecture Analysis

### External Transfer (30-Day Monthly & Peak Rates)

| Metric | Scenario A (Portfolio) | Scenario B (Interview-Scale) |
| --- | ---: | ---: |
| **Monthly ingress** (uploads, client → platform) | `8.79 GiB` (`9.44 GB` dec.) | **`4.72 TB` dec.** (`4.29 TiB`) |
| **Monthly egress** (downloads, platform → client) | `29.30 GiB` (`31.46 GB` dec.) | **`15.73 TB` dec.** (`14.31 TiB`) |
| **Combined external transfer** *(ingress + egress — NOT egress!)* | `38.09 GiB` (`40.89 GB` dec.) | **`20.45 TB` dec.** (`18.60 TiB`) |
| Peak external **ingress** / **egress** / **combined** (`5×`) | `0.15` / `0.49` / `0.63 Mbps` | `72.82` / `242.73` / **`315.54 Mbps`** |

### App-Server vs. Object-Storage Traffic (Scenario B — Exact `59.51%` Simple / `40.49%` Multipart Split)

> **Important distinction:** Figures below represent **aggregate application traffic** (sum of inbound + outbound bytes) assuming **simultaneous** `5×` peak transfer and background verification rates — **not** raw required NIC link speed. Full-duplex links carry RX and TX separately, and TLS/HTTP/TCP overhead plus burst headroom require sizing link capacity above aggregate averages.

| Architecture Scenario | Traffic Passing Through Spring Boot | App Server Aggregate Peak / Monthly | Object Storage Aggregate Peak | Reduction vs. A |
| --- | --- | ---: | ---: | ---: |
| **A. All proxied** | Simple up (`2×`), multipart up (`2×`), downloads (`2×`); inline SHA-256 | **`631.09 Mbps`** (`40.89 TB/mo`) | `315.54 Mbps` | Baseline |
| **B. Direct multipart only** | Simple up (`2×`), downloads (`2×`), multipart verify read (`1×` of `40.49%`) | **`601.61 Mbps`** (`38.98 TB/mo`) | `345.02 Mbps` | **`-4.7%`** |
| **C. Direct multipart + pre-signed downloads** | Simple up (`2×`), multipart verify read (`1×` of `40.49%`); `0` download bytes | **`116.15 Mbps`** (`7.53 TB/mo`) | `345.02 Mbps` | **`-81.6%`** |
| **D. All transfers direct** | `0` client file bytes; background SHA-256 verify read (`1×` of `100%` uploads) | **`72.82 Mbps`** (`4.72 TB/mo`) | `388.36 Mbps` | **`-88.5%`** |

*(Scenario A aggregate peaks — App Server / Object Storage: **A** `1.26 / 0.63 Mbps`, **B** `1.20 / 0.69 Mbps`, **C** `0.23 / 0.69 Mbps`, **D** `0.15 / 0.78 Mbps`.)*

---

## 6. Memory & Concurrency Analysis

- **Streaming vs. buffering:** Streaming consumes **`~4 MiB/stream`** (buffers + HTTP/TLS/SDK overhead, not zero); an `8 MiB` chunk need not be buffered whole. `10` concurrent `1 GiB` uploads ≈ **`~10 GiB` buffered (OOM risk)** vs. **`~40 MiB` streamed**.
- **`DAU` is NOT simultaneous active users.** Daily traffic spreads across 24 hours with bursts modeled by `5×`.

| Concurrency Measure | Scenario A (Portfolio) | Scenario B (Interview-Scale) |
| --- | ---: | ---: |
| Max concurrent uploads **per user** | `3` | `3` |
| Theoretical max across **all registered users** (`× 3`) | `300` | `300,000` |
| Theoretical max across **DAU** (`× 3`) | `60` | `30,000` |
| Expected upload concurrency (**Little's Law**, peak `λ × W`) | `W=4s: 0.01` / `10s: 0.03` / `60s: 0.21` | `W=4s: 6.9` / `10s: 17.4` / `60s: 104.2` |
| Concurrent HTTP requests (**Little's Law**, peak) | DL (`2s`): `0.02`; meta (`0.1s`): `0.002` | DL (`2s`): `11.6`; meta (`0.1s`): `0.87` |
| Concurrent multipart parts (peak) | `0.002` (`W=2s`) / `0.01` (`×3` parallel) | `0.90` (`W=2s`) / `3.13` (`1.04` active × `3`) |

---

## 7. Bottleneck Hypotheses & Infrastructure Recommendations

### Bottleneck Hypotheses *(To Validate via Measurement)*
- **Network bandwidth / egress** — likely first cloud limit in Scen. B (`15.73 TB/mo` egress, `315.5 Mbps` peak combined).
- **Disk capacity** — likely first limit on a small portfolio VPS (`40–80 GB` SSD).
- **App thread pool / DB connection pool** — risk under slow proxy uploads (`~104` streams at `W = 60 s`) or if a DB transaction stays open across storage I/O.
- **Background SHA-256 verification & storage disk I/O** — share IOPS/bandwidth with downloads during bursts.
- **PostgreSQL query CPU** — hypothesized late bottleneck at `~16.7` peak HTTP RPS, pending real `EXPLAIN ANALYZE` checks.

### Infrastructure Sizing *(Planning Ranges — `1×` Physical + DB Upper Bound + `15 GiB` OS/Docker + `5 GiB` tmp/logs + `30%` Headroom)*

| Environment | Compute (CPU / RAM) | Storage Sizing | Network Link | Caveat |
| --- | --- | --- | --- | --- |
| **1. Local Dev (`16 GiB` laptop)** | `i5-12500H`; cap WSL 2 to `4–6 GiB` | Named Docker volumes (`171 GiB` free on `C:` at audit) | Localhost | Measure real RAM via `docker stats` |
| **2. Budget Portfolio VPS** | `2 vCPU`, `2–4 GiB` RAM *(assumed)* | Full Scen. A 1-yr + overhead needs **`111.9 GiB` (`~120.2 GB` dec.)** | `100 Mbps+` (check monthly egress caps) | A `40–80 GB` VPS **cannot** hold full Scen. A or `200 GiB` quota ceiling — lower default quota (e.g., `250–500 MiB/user`) or use external storage. **Single-node, no HA** |
| **3. Interview-Scale (Hypothetical)** | `2–4` stateless app nodes (`2–4 vCPU`, `4–8 GiB`) + Postgres (`4 vCPU`, `16 GiB`) | **`43,000 GiB` (`~42.0 TiB` / `46.2 TB` dec.)** (`1×` + headroom); **`~96.8 TiB+`** raw if `3×` replicated | `1 Gbps+` full-duplex + Scenario C/D direct transfers | Purely conceptual — benchmark before sizing real production |

---

## 8. Sensitivity Analysis (Scenario B Base)

| Change | Monthly Ingress | Monthly Egress | Combined | Peak External | Key Impact |
| --- | ---: | ---: | ---: | ---: | --- |
| **Base (Scenario B)** | `4.72 TB` | `15.73 TB` | `20.45 TB` | `315.54 Mbps` | Storage & egress dominate |
| **Avg size `5 → 50 MiB` (`10×`)** | `47.19 TB` | `157.29 TB` | `204.47 TB` | `3.16 Gbps` | Direct transfers / CDN mandatory |
| **`DAU × 10` (`100k DAU`)** | `47.19 TB` | `157.29 TB` | `204.47 TB` | `3.16 Gbps` (`75.2` peak file RPS) | Same bandwidth jump **plus** `10×` DB rows |
| **Downloads `× 10` (`R:W = 33.3:1`)** | `4.72 TB` | `157.29 TB` | `162.01 TB` | `2.43 Gbps` out | Egress dominates overwhelmingly |
| **`10` concurrent `1 GiB` uploads** | `10 GiB` burst | — | — | Saturates `100 Mbps` for `~859 s` (`14.3 min`) | `~40 MiB` streamed vs `~10 GiB` buffered (OOM) |

---

## 9. Key Engineering Implications & Remaining Uncertainties

**Implications:** (1) Streaming is mandatory; (2) never hold DB connections across object storage I/O; (3) pre-signed **downloads** drive the biggest app-server bandwidth drop (`-81.6%` combined with direct multipart vs. `-4.7%` for direct multipart alone); (4) configurable quotas protect finite VPS disk; (5) modular monolith fits Scenario A (`0.033` peak HTTP RPS, `~27 MiB` DB upper bound).

**Remaining Uncertainties:** Unmeasured SeaweedFS/Spring Boot/PostgreSQL runtime RAM and IOPS; true file-size distribution, version-update rate, and deletion rate; actual PostgreSQL index/vacuum overhead; VPS/cloud egress pricing and caps.
