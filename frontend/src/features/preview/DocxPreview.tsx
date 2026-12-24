import { useEffect, useState } from "react";
import { AlertCircle, AlertTriangle, Loader2 } from "lucide-react";
import { parseDocxSafely, type DocxRun, type ParsedDocx } from "./previewUtils";

interface DocxPreviewProps {
  blob: Blob;
}

function renderRuns(runs: DocxRun[]) {
  return runs.map((r, i) => {
    let className = "";
    if (r.bold) className += " font-semibold";
    if (r.italic) className += " italic";
    if (r.underline) className += " underline";
    return (
      <span key={i} className={className || undefined}>
        {r.text}
      </span>
    );
  });
}

export function DocxPreview({ blob }: DocxPreviewProps) {
  const [parsed, setParsed] = useState<ParsedDocx | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let active = true;
    parseDocxSafely(blob)
      .then((res) => {
        if (active) setParsed(res);
      })
      .catch((err: unknown) => {
        if (active) setError(err instanceof Error ? err.message : "Could not preview document.");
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
          <h3 className="text-sm font-semibold">Unable to preview DOCX</h3>
          <p className="mt-1.5 text-xs text-zinc-400">{error}</p>
        </div>
      </div>
    );
  }

  if (!parsed) {
    return (
      <div className="flex h-full items-center justify-center gap-2 text-sm text-zinc-400">
        <Loader2 className="h-4 w-4 animate-spin text-[#3FC1C9]" />
        Parsing document safely…
      </div>
    );
  }

  return (
    <div className="flex h-full w-full flex-col overflow-hidden p-4 sm:p-6">
      <div className="mx-auto flex h-full w-full max-w-4xl flex-col overflow-hidden rounded-xl border border-zinc-800 bg-zinc-900/60 shadow-2xl">
        <div className="flex items-center justify-between border-b border-zinc-800 bg-zinc-900 px-5 py-2 text-[11px] text-zinc-400">
          <span>Safe read-only text preview</span>
          <span>Macros, scripts &amp; external content disabled</span>
        </div>

        {parsed.truncated && (
          <div className="flex items-center gap-2 border-b border-amber-500/20 bg-amber-500/10 px-5 py-2 text-xs text-amber-300">
            <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
            Long document truncated for safe preview. Download to read the full file.
          </div>
        )}

        <div className="flex-1 overflow-auto bg-white p-6 text-zinc-900 sm:p-10">
          <article className="mx-auto max-w-3xl space-y-3 text-[15px] leading-relaxed">
            {parsed.blocks.length === 0 ? (
              <p className="text-sm text-zinc-500 italic">No readable text blocks found in this document.</p>
            ) : (
              parsed.blocks.map((block, idx) => {
                if (block.kind === "heading") {
                  if (block.level === 1) {
                    return (
                      <h1 key={idx} className="pt-2 text-2xl font-bold tracking-tight text-zinc-950">
                        {renderRuns(block.runs)}
                      </h1>
                    );
                  }
                  if (block.level === 2) {
                    return (
                      <h2 key={idx} className="pt-2 text-xl font-semibold text-zinc-900">
                        {renderRuns(block.runs)}
                      </h2>
                    );
                  }
                  return (
                    <h3 key={idx} className="pt-1 text-lg font-semibold text-zinc-800">
                      {renderRuns(block.runs)}
                    </h3>
                  );
                }
                if (block.kind === "table") {
                  return (
                    <div key={idx} className="my-4 overflow-x-auto rounded border border-zinc-300">
                      <table className="w-full border-collapse text-left text-xs">
                        <tbody className="divide-y divide-zinc-200">
                          {block.rows.map((row, ri) => (
                            <tr key={ri} className={ri === 0 ? "bg-zinc-100 font-semibold" : ""}>
                              {row.map((cell, ci) => (
                                <td key={ci} className="border-r border-zinc-200 px-3 py-1.5 align-top last:border-r-0">
                                  {cell}
                                </td>
                              ))}
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  );
                }
                return (
                  <p
                    key={idx}
                    className={block.isListItem ? "pl-5 before:mr-2 before:content-['•']" : ""}
                  >
                    {renderRuns(block.runs)}
                  </p>
                );
              })
            )}
          </article>
        </div>
      </div>
    </div>
  );
}
