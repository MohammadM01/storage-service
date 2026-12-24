import { useMemo } from "react";
import { AlertTriangle } from "lucide-react";
import { parseBoundedCsv } from "./previewUtils";

interface CsvPreviewProps {
  text: string;
  byteTruncated: boolean;
}

export function CsvPreview({ text, byteTruncated }: CsvPreviewProps) {
  const parsed = useMemo(() => parseBoundedCsv(text), [text]);

  if (parsed.headers.length === 0) {
    return (
      <div className="flex h-full items-center justify-center p-8 text-sm text-zinc-400">
        This CSV file appears to be empty.
      </div>
    );
  }

  return (
    <div className="flex h-full w-full flex-col overflow-hidden p-4 sm:p-6">
      <div className="mx-auto flex h-full w-full max-w-6xl flex-col overflow-hidden rounded-xl border border-zinc-800 bg-zinc-950 shadow-2xl">
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-zinc-800 bg-zinc-900/80 px-4 py-2 text-xs text-zinc-400">
          <span className="font-mono tabular-nums">
            {parsed.rows.length.toLocaleString()} rows × {parsed.headers.length} columns
          </span>
          <span className="text-[11px] text-zinc-500">Read-only · Formulas are never evaluated</span>
        </div>

        {(byteTruncated || parsed.truncatedRows || parsed.truncatedCols) && (
          <div className="flex items-center gap-2 border-b border-amber-500/20 bg-amber-500/10 px-4 py-2 text-xs text-amber-300">
            <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
            Preview is bounded (up to 2 MiB, 1,000 rows, 50 columns). Download to view the complete table.
          </div>
        )}

        <div className="flex-1 overflow-auto">
          <table className="w-full border-collapse text-left text-xs text-zinc-200">
            <thead className="sticky top-0 z-20 bg-zinc-900">
              <tr>
                <th className="sticky left-0 z-30 w-12 border-b border-r border-zinc-800 bg-zinc-900 px-2 py-2 text-center font-mono text-[11px] text-zinc-500">
                  #
                </th>
                {parsed.headers.map((h, ci) => (
                  <th
                    key={ci}
                    className="min-w-[120px] max-w-[300px] truncate border-b border-r border-zinc-800 px-3 py-2 font-semibold text-zinc-100"
                    title={h}
                  >
                    {h}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody className="divide-y divide-zinc-800/80">
              {parsed.rows.map((row, ri) => (
                <tr key={ri} className="hover:bg-zinc-900/50">
                  <td className="sticky left-0 z-10 border-r border-zinc-800 bg-zinc-950 px-2 py-1.5 text-center font-mono text-[11px] text-zinc-500 tabular-nums">
                    {ri + 1}
                  </td>
                  {row.map((cell, ci) => (
                    <td
                      key={ci}
                      className="max-w-[320px] truncate border-r border-zinc-800/60 px-3 py-1.5 font-mono text-[12px] text-zinc-300"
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
      </div>
    </div>
  );
}
