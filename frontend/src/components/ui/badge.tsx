import * as React from "react";
import { cva, type VariantProps } from "class-variance-authority";
import { cn } from "@/lib/utils";

const badgeVariants = cva(
  "inline-flex items-center rounded-md border px-2 py-0.5 text-xs font-medium transition-colors",
  {
    variants: {
      variant: {
        default: "border-primary/20 bg-accent text-accent-foreground",
        secondary: "border-border bg-muted text-secondary-foreground",
        outline: "border-border text-muted-foreground",
        destructive: "border-destructive/20 bg-destructive/10 text-destructive",
        success: "border-emerald-700/20 bg-emerald-700/10 text-emerald-800 dark:border-emerald-400/20 dark:bg-emerald-400/12 dark:text-emerald-300",
        warning: "border-amber-600/20 bg-amber-500/12 text-amber-800 dark:border-amber-400/20 dark:bg-amber-400/12 dark:text-amber-300",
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
