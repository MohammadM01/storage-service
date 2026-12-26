/**
 * Explicit runtime mode flag for standalone frontend-only guest-demo hosting
 * (e.g., Vercel Hobby via `VITE_STANDALONE_DEMO=true`).
 * Defaults to false so full-stack development and production deployments stay unchanged.
 */
export const IS_STANDALONE_DEMO =
  String(import.meta.env.VITE_STANDALONE_DEMO ?? "").trim().toLowerCase() === "true";
