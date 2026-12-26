export interface MultipartWorkerPoolOptions<T> {
  items: readonly T[];
  initialConcurrency: number;
  minConcurrency: number;
  maxConcurrency: number;
  signal: AbortSignal;
  isPaused: () => boolean;
  /**
   * Executes one work item. Return `{ ok: true }` when done, `{ ok: false, retryable: true }`
   * to step concurrency down and let caller retry/requeue if needed, or throw for fatal errors.
   */
  runItem: (
    item: T,
    controls: {
      stepDown: () => void;
      stepUp: () => void;
      getTargetConcurrency: () => number;
      getActiveWorkers: () => number;
    }
  ) => Promise<void>;
  /**
   * Optional async hook executed right after all worker promises settle (for flushing
   * batched confirmations even if a partial batch remains). Always awaited even on errors.
   */
  onSettled?: (context: { fatalError: unknown; paused: boolean; aborted: boolean }) => Promise<void>;
  /**
   * Called when an inactive worker is woken to re-check queue/target state.
   */
  idlePollMs?: number;
}

export interface MultipartWorkerPoolResult {
  settledWorkers: number;
  claimedCount: number;
  completedCount: number;
  peakActiveWorkers: number;
  finalTargetConcurrency: number;
  fatalError: unknown;
  paused: boolean;
  aborted: boolean;
}

/**
 * Deadlock-free adaptive worker pool for multipart uploads.
 *
 * Guarantees:
 * - Always checks queue exhaustion (`cursor >= items.length`) BEFORE checking whether a worker
 *   is above `activeLaneTarget` — inactive workers can NEVER sleep forever after work ends.
 * - Immediately wakes sleeping workers whenever `cursor` hits the end, `activeLaneTarget` rises,
 *   a fatal error occurs, or `signal` aborts.
 * - Always settles every worker promise and awaits `onSettled` before returning.
 */
export async function runAdaptiveMultipartPool<T>(
  options: MultipartWorkerPoolOptions<T>
): Promise<MultipartWorkerPoolResult> {
  const { items, minConcurrency, maxConcurrency, signal, isPaused, runItem, onSettled } = options;
  const idlePollMs = options.idlePollMs ?? 150;

  const clampedMin = Math.max(1, minConcurrency);
  const clampedMax = Math.max(clampedMin, maxConcurrency);
  let activeLaneTarget = Math.min(clampedMax, Math.max(clampedMin, options.initialConcurrency));

  let cursor = 0;
  let claimedCount = 0;
  let completedCount = 0;
  let activeWorkers = 0;
  let peakActiveWorkers = 0;
  let fatalError: unknown = null;

  const waiters = new Set<() => void>();
  const wakeAll = () => {
    for (const wake of waiters) {
      wake();
    }
    waiters.clear();
  };

  const waitUntilWoken = (ms: number): Promise<void> =>
    new Promise<void>((resolve) => {
      if (signal.aborted || fatalError !== null || isPaused() || cursor >= items.length) {
        resolve();
        return;
      }
      const timer = setTimeout(() => {
        waiters.delete(onWake);
        signal.removeEventListener("abort", onWake);
        resolve();
      }, ms);
      const onWake = () => {
        clearTimeout(timer);
        waiters.delete(onWake);
        signal.removeEventListener("abort", onWake);
        resolve();
      };
      waiters.add(onWake);
      signal.addEventListener("abort", onWake, { once: true });
    });

  const controls = {
    stepDown: () => {
      const next = Math.max(clampedMin, activeLaneTarget - 1);
      if (next !== activeLaneTarget) {
        activeLaneTarget = next;
        wakeAll();
      }
    },
    stepUp: () => {
      const next = Math.min(clampedMax, activeLaneTarget + 1);
      if (next !== activeLaneTarget) {
        activeLaneTarget = next;
        wakeAll();
      }
    },
    getTargetConcurrency: () => activeLaneTarget,
    getActiveWorkers: () => activeWorkers,
  };

  const spawnLanes = Math.min(clampedMax, items.length);
  let settledWorkers = 0;

  const workerLoop = async (workerIndex: number): Promise<void> => {
    try {
      while (fatalError === null && !signal.aborted && !isPaused()) {
        // CRITICAL: check queue exhaustion BEFORE sleeping on adaptive lane target!
        if (cursor >= items.length) {
          break;
        }
        if (workerIndex >= activeLaneTarget) {
          await waitUntilWoken(idlePollMs);
          continue;
        }
        const idx = cursor++;
        if (idx >= items.length) {
          // Wake any other sleeping workers immediately so Promise.all settles with zero tail wait.
          wakeAll();
          break;
        }
        if (cursor >= items.length) {
          wakeAll();
        }
        claimedCount++;
        activeWorkers++;
        if (activeWorkers > peakActiveWorkers) {
          peakActiveWorkers = activeWorkers;
        }
        try {
          await runItem(items[idx], controls);
          completedCount++;
        } catch (err) {
          if (fatalError === null && !signal.aborted && !isPaused()) {
            fatalError = err;
            wakeAll();
          }
          break;
        } finally {
          activeWorkers = Math.max(0, activeWorkers - 1);
        }
      }
    } finally {
      settledWorkers++;
      wakeAll();
    }
  };

  if (spawnLanes > 0) {
    await Promise.all(Array.from({ length: spawnLanes }, (_, idx) => workerLoop(idx)));
  }

  const paused = isPaused();
  const aborted = signal.aborted;
  if (onSettled) {
    try {
      await onSettled({ fatalError, paused, aborted });
    } catch (flushErr) {
      if (fatalError === null) {
        fatalError = flushErr;
      }
    }
  }

  return {
    settledWorkers,
    claimedCount,
    completedCount,
    peakActiveWorkers,
    finalTargetConcurrency: activeLaneTarget,
    fatalError,
    paused,
    aborted,
  };
}
