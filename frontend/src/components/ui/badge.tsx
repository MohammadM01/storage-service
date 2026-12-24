import * as React from "react";
import { cva, type VariantProps } from "class-variance-authority";
import { cn } from "@/lib/utils";

const badgeVariants = cva(
  "inline-flex items-center gap-1 rounded-md border px-2 py-0.5 text-[11.5px] font-medium leading-4 transition-colors",
  {
    variants: {
      variant: {
        default: "border-brand-turquoise/30 bg-accent text-accent-foreground",
        secondary: "border-border bg-muted text-secondary-foreground",
        outline: "border-border text-muted-foreground",
        coral: "border-brand-coral/25 bg-brand-coral/12 text-brand-coral-deep",
        destructive: "border-destructive/25 bg-destructive/10 text-destructive",
        success: "border-emerald-700/20 bg-emerald-600/10 text-emerald-800 dark:border-emerald-400/25 dark:bg-emerald-400/12 dark:text-emerald-300",
        warning: "border-amber-600/25 bg-amber-500/12 text-amber-800 dark:border-amber-400/25 dark:bg-amber-400/12 dark:text-amber-300",
      },
    },
    defaultVariants: {
      variant: "default",
    },
  }
);

export interface BadgeProps
  extends React.HTMLAttributes<HTMLSpanElement>,
    VariantProps<typeof badgeVariants> {}

export function Badge({ className, variant, ...props }: BadgeProps) {
  return <span className={cn(badgeVariants({ variant }), className)} {...props} />;
}
