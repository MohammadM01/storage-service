import { useEffect, useState } from "react";
import { AlertCircle, AlertTriangle, Loader2 } from "lucide-react";
import { parseXlsxSafely, type ParsedXlsx } from "./previewUtils";

interface XlsxPreviewProps {
  blob: Blob;
}

export function XlsxPreview({ blob }: XlsxPreviewProps) {
  const [parsed, setParsed] = useState<ParsedXlsx | null>(null);
  const [activeSheetIdx, setActiveSheetIdx] = useState(0);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let active = true;
    parseXlsxSafely(blob)
      .then((res) => {
        if (active) setParsed(res);
      })
      .catch((err: unknown) => {
        if (active) setError(err instanceof Error ? err.message : "Could not preview spreadsheet.");
      });
    return () => {
      active = false;
    };
  }, [blob]);

  if (error) {
    return (
      <div className="flex h-full items-center justify-center p-8">
        <div className="max-w-md rounded-2xl border border-zinc-800 bg-zinc-900 p-6 text-center text-zinc-200">
          <AlertCircle className="mx-auto mb-3 h-10 w-10 text-rose-400" />
          <h3 className="text-sm font-semibold">Unable to preview XLSX</h3>
          <p className="mt-1.5 text-xs text-zinc-400">{error}</p>
        </div>
      </div>
    );
  }

  if (!parsed) {
    return (
      <div className="flex h-full items-center justify-center gap-2 text-sm text-zinc-400">
        <Loader2 className="h-4 w-4 animate-spin text-[#3FC1C9]" />
        Parsing workbook safely…
      </div>
    );
  }

  const sheet = parsed.sheets[activeSheetIdx] ?? parsed.sheets[0];

  return (
    <div className="flex h-full w-full flex-col overflow-hidden p-4 sm:p-6">
      <div className="mx-auto flex h-full w-full max-w-6xl flex-col overflow-hidden rounded-xl border border-zinc-800 bg-zinc-950 shadow-2xl">
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-zinc-800 bg-zinc-900/80 px-4 py-2 text-xs text-zinc-400">
          <div className="flex flex-wrap items-center gap-1">
            {parsed.sheets.map((s, idx) => (
              <button
                key={`${s.name}-${idx}`}
                type="button"
                onClick={() => setActiveSheetIdx(idx)}
                className={`rounded-md px-2.5 py-1 text-xs font-medium transition-colors cursor-pointer ${
                  idx === activeSheetIdx
                    ? "bg-[#3FC1C9] text-zinc-950"
                    : "text-zinc-300 hover:bg-zinc-800"
                }`}
              >
                {s.name}
              </button>
            ))}
          </div>
          <span className="text-[11px] text-zinc-500">Read-only · Formulas never evaluated</span>
        </div>

        {sheet && (sheet.truncatedRows || sheet.truncatedCols) && (
          <div className="flex items-center gap-2 border-b border-amber-500/20 bg-amber-500/10 px-4 py-2 text-xs text-amber-300">
            <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
            Sheet preview is bounded to 500 rows × 50 columns. Download to view the complete workbook.
          </div>
        )}

        {!sheet || sheet.rows.length === 0 ? (
          <div className="flex flex-1 items-center justify-center p-8 text-sm text-zinc-400">
            This sheet contains no visible cell values.
          </div>
        ) : (
          <div className="flex-1 overflow-auto">
            <table className="w-full border-collapse text-left text-xs text-zinc-200">
              <thead className="sticky top-0 z-20 bg-zinc-900">
                <tr>
                  <th className="sticky left-0 z-30 w-12 border-b border-r border-zinc-800 bg-zinc-900 px-2 py-2 text-center font-mono text-[11px] text-zinc-500">
                    #
                  </th>
                  {sheet.headers.map((h) => (
                    <th
                      key={h}
                      className="min-w-[100px] border-b border-r border-zinc-800 px-3 py-2 text-center font-mono font-semibold text-zinc-300"
                    >
                      {h}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody className="divide-y divide-zinc-800/80">
                {sheet.rows.map((row, ri) => (
                  <tr key={ri} className="hover:bg-zinc-900/50">
                    <td className="sticky left-0 z-10 border-r border-zinc-800 bg-zinc-950 px-2 py-1.5 text-center font-mono text-[11px] text-zinc-500 tabular-nums">
                      {ri + 1}
                    </td>
                    {row.map((cell, ci) => (
                      <td
                        key={ci}
                        className="max-w-[280px] truncate border-r border-zinc-800/60 px-3 py-1.5 font-mono text-[12px] text-zinc-300"
                        title={cell}
                      >
                        {cell}
                      </td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </div>
  );
}
