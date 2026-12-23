import { cn } from "@/lib/utils";

interface ObstrixLogoProps {
  className?: string;
  showWordmark?: boolean;
  size?: "sm" | "md" | "lg";
  /** Use "inverse" on Deep Burgundy / brand hero surfaces (sidebar, auth panel). */
  variant?: "default" | "inverse";
}

/**
 * Temporary original OBSTRIX geometric O monogram formed from a faceted
 * hexagonal outer ring enclosing two stacked object-storage layers.
 */
export function ObstrixLogo({
  className,
  showWordmark = true,
  size = "md",
  variant = "default",
}: ObstrixLogoProps) {
  const iconSize = size === "sm" ? "h-6 w-6" : size === "lg" ? "h-8 w-8" : "h-7 w-7";
  const textSize = size === "sm" ? "text-[16px]" : size === "lg" ? "text-[22px]" : "text-[18px]";

  const ringClass = variant === "inverse" ? "text-brand-blush" : "text-primary";
  const layerClass =
    variant === "inverse"
      ? "text-brand-rose"
      : "text-brand-rose dark:text-brand-wine";

  return (
    <span className={cn("inline-flex items-center gap-2 select-none", className)}>
      <svg
        xmlns="http://www.w3.org/2000/svg"
        viewBox="0 0 32 32"
        fill="none"
        aria-hidden="true"
        className={cn(iconSize, "shrink-0")}
      >
        {/* Outer geometric hexagonal O ring */}
        <path
          fillRule="evenodd"
          clipRule="evenodd"
          d="M16 3L27.2 9.5V22.5L16 29L4.8 22.5V9.5L16 3ZM16 8.2L9.2 12.1V19.9L16 23.8L22.8 19.9V12.1L16 8.2Z"
          fill="currentColor"
          className={ringClass}
        />
        {/* Inner stacked object-storage layers */}
        <rect x="12.2" y="12.6" width="7.6" height="2.7" rx="0.8" fill="currentColor" className={layerClass} />
        <rect x="12.2" y="16.7" width="7.6" height="2.7" rx="0.8" fill="currentColor" className={layerClass} />
      </svg>
      {showWordmark && (
        <span
          className={cn(
            "font-display font-bold leading-none tracking-[0.04em]",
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
