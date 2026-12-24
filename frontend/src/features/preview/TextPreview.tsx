import { useMemo, useState } from "react";
import { AlertTriangle, Hash, WrapText } from "lucide-react";
import { Button } from "@/components/ui/button";

interface TextPreviewProps {
  text: string;
  truncated: boolean;
}

export function TextPreview({ text, truncated }: TextPreviewProps) {
  const [lineNumbers, setLineNumbers] = useState(true);
  const [wordWrap, setWordWrap] = useState(true);
  const lines = useMemo(() => text.split(/\r?\n/), [text]);

  return (
    <div className="flex h-full w-full flex-col overflow-hidden p-4 sm:p-6">
      <div className="mx-auto flex h-full w-full max-w-5xl flex-col overflow-hidden rounded-xl border border-zinc-800 bg-zinc-950 shadow-2xl">
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-zinc-800 bg-zinc-900/80 px-4 py-2 text-xs text-zinc-400">
          <span className="font-mono tabular-nums">{lines.length.toLocaleString()} lines</span>
          <div className="flex items-center gap-1.5">
            <Button
              type="button"
              variant="ghost"
              size="sm"
              onClick={() => setLineNumbers((v) => !v)}
              className={`h-7 rounded-md px-2.5 text-xs ${
                lineNumbers ? "bg-zinc-800 text-zinc-100" : "text-zinc-400 hover:text-zinc-200"
              }`}
            >
              <Hash className="mr-1 h-3.5 w-3.5" />
              Line numbers
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="sm"
              onClick={() => setWordWrap((v) => !v)}
              className={`h-7 rounded-md px-2.5 text-xs ${
                wordWrap ? "bg-zinc-800 text-zinc-100" : "text-zinc-400 hover:text-zinc-200"
              }`}
            >
              <WrapText className="mr-1 h-3.5 w-3.5" />
              Wrap
            </Button>
          </div>
        </div>

        {truncated && (
          <div className="flex items-center gap-2 border-b border-amber-500/20 bg-amber-500/10 px-4 py-2 text-xs text-amber-300">
            <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
            Showing first 2 MiB of this text file for safe preview. Download to inspect the full file.
          </div>
        )}

        <div className="flex-1 overflow-auto p-4 font-mono text-[13px] leading-relaxed text-zinc-200">
          {lineNumbers ? (
            <table className="w-full border-collapse">
              <tbody>
                {lines.map((line, i) => (
                  <tr key={i} className="hover:bg-zinc-900/60">
                    <td className="w-12 select-none pr-4 text-right align-top text-zinc-600 tabular-nums">
                      {i + 1}
                    </td>
                    <td className={wordWrap ? "whitespace-pre-wrap break-words" : "whitespace-pre"}>
                      {line || "\u200B"}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          ) : (
            <pre className={wordWrap ? "whitespace-pre-wrap break-words" : "whitespace-pre"}>
              {text}
            </pre>
          )}
        </div>
      </div>
    </div>
  );
}
