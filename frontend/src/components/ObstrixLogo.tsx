import { cn } from "@/lib/utils";

interface ObstrixLogoProps {
  className?: string;
  showWordmark?: boolean;
  size?: "sm" | "md" | "lg";
  /** Use "inverse" on Deep Blue / Dark Navy hero surfaces (sidebar, auth panel). */
  variant?: "default" | "inverse";
}

/**
 * Original OBSTRIX geometric O monogram combining an architectural open-ring
 * storage shell with an interlocking turquoise modular block. Crisp down to 16px.
 */
export function ObstrixLogo({
  className,
  showWordmark = true,
  size = "md",
  variant = "default",
}: ObstrixLogoProps) {
  const iconSize = size === "sm" ? "h-6 w-6" : size === "lg" ? "h-9 w-9" : "h-7 w-7";
  const textSize = size === "sm" ? "text-[15.5px]" : size === "lg" ? "text-[22px]" : "text-[17.5px]";

  const shellClass =
    variant === "inverse"
      ? "text-brand-cloud"
      : "text-brand-navy dark:text-brand-cloud";

  return (
    <span className={cn("inline-flex items-center gap-2.5 select-none", className)}>
      <svg
        xmlns="http://www.w3.org/2000/svg"
        viewBox="0 0 32 32"
        fill="none"
        aria-hidden="true"
        className={cn(iconSize, "shrink-0")}
      >
        {/* Outer interlocking storage shell forming the O */}
        <path
          d="M4 10.5C4 6.91 6.91 4 10.5 4H16.5V9.5H11C10.17 9.5 9.5 10.17 9.5 11V21C9.5 21.83 10.17 22.5 11 22.5H21C21.83 22.5 22.5 21.83 22.5 21V16.5H28V21.5C28 25.09 25.09 28 21.5 28H10.5C6.91 28 4 25.09 4 21.5V10.5Z"
          fill="currentColor"
          className={shellClass}
        />
        {/* Interlocking modular turquoise storage block */}
        <rect
          x="19"
          y="4"
          width="9"
          height="9.25"
          rx="2.2"
          className="fill-brand-turquoise"
        />
      </svg>
      {showWordmark && (
        <span
          className={cn(
            "font-display font-bold leading-none tracking-[-0.015em]",
            variant === "inverse" ? "text-sidebar-foreground" : "text-foreground",
            textSize
          )}
        >
          OBSTRIX
        </span>
      )}
    </span>
  );
}
