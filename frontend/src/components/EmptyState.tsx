import type { ReactNode } from "react";
import {
  EmptyVaultIllustration,
  type EmptyIllustrationVariant,
} from "@/components/EmptyVaultIllustration";
import { cn } from "@/lib/utils";

interface EmptyStateProps {
  variant?: EmptyIllustrationVariant;
  title: string;
  description: string;
  action?: ReactNode;
  className?: string;
  compact?: boolean;
}

/**
 * Compact, inviting, well-proportioned empty state shared across OBSTRIX screens.
 */
export function EmptyState({
  variant = "files",
  title,
  description,
  action,
  className,
  compact = false,
}: EmptyStateProps) {
  return (
    <div
      className={cn(
        "flex flex-col items-center justify-center rounded-2xl border border-border-subtle bg-card text-center shadow-card",
        compact ? "px-6 py-8" : "px-6 py-10 sm:py-12",
        className
      )}
    >
      <EmptyVaultIllustration
        variant={variant}
        className={compact ? "mb-3 h-20 w-32" : "mb-3.5 h-24 w-40"}
      />
      <h2 className="font-display text-[16.5px] font-semibold tracking-[-0.015em] text-foreground">
        {title}
      </h2>
      <p className="mt-1 max-w-sm text-[13.5px] leading-relaxed text-muted-foreground">
        {description}
      </p>
      {action && <div className="mt-4 flex flex-wrap items-center justify-center gap-2.5">{action}</div>}
    </div>
  );
}
