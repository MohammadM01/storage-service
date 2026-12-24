import { Moon, Sun } from "lucide-react";
import { Button } from "@/components/ui/button";
import { useTheme } from "@/components/ThemeProvider";
import { cn } from "@/lib/utils";

export function ThemeToggle({
  showLabel = false,
  variant = "default",
}: {
  showLabel?: boolean;
  variant?: "default" | "sidebar";
}) {
  const { theme, toggleTheme } = useTheme();
  const isDark = theme === "dark";

  const colorClass =
    variant === "sidebar"
      ? "text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:ring-sidebar-accent"
      : "text-muted-foreground hover:text-foreground";

  return (
    <Button
      type="button"
      variant="ghost"
      size={showLabel ? "sm" : "icon-sm"}
      onClick={toggleTheme}
      aria-label={isDark ? "Switch to light mode" : "Switch to dark mode"}
      title={isDark ? "Switch to light mode" : "Switch to dark mode"}
      className={cn(showLabel && "w-full justify-start gap-2.5", colorClass)}
    >
      {isDark ? <Sun className="h-4 w-4 shrink-0" strokeWidth={1.75} /> : <Moon className="h-4 w-4 shrink-0" strokeWidth={1.75} />}
      {showLabel && <span>{isDark ? "Light mode" : "Dark mode"}</span>}
    </Button>
  );
}
