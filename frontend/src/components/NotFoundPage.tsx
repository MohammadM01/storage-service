import { Link } from "react-router-dom";
import { ArrowLeft } from "lucide-react";
import { EmptyVaultIllustration } from "@/components/EmptyVaultIllustration";
import { ObstrixLogo } from "@/components/ObstrixLogo";
import { Button } from "@/components/ui/button";

export function NotFoundPage() {
  return (
    <div className="flex min-h-screen flex-col items-center justify-center bg-background px-6 py-12 text-center">
      <ObstrixLogo size="md" className="mb-8" />
      <EmptyVaultIllustration variant="search" className="h-28 w-44 opacity-95" />
      <p className="mt-4 font-mono text-xs uppercase tracking-[0.14em] text-muted-foreground">
        Error 404
      </p>
      <h1 className="mt-1.5 font-display text-[28px] font-semibold tracking-[-0.03em] text-foreground">
        Page not found
      </h1>
      <p className="mt-2 max-w-sm text-sm text-muted-foreground">
        The page you requested does not exist or may have been moved.
      </p>
      <Button asChild className="mt-6">
        <Link to="/">
          <ArrowLeft className="h-4 w-4" />
          Back to My Files
        </Link>
      </Button>
    </div>
  );
}
