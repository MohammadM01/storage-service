import type { ReactNode } from "react";
import { AuthArtwork } from "@/components/AuthArtwork";
import { ThemeToggle } from "@/components/ThemeToggle";
import { ObstrixLogo } from "@/components/ObstrixLogo";

export function AuthLayout({
  title,
  subtitle,
  children,
}: {
  title: string;
  subtitle: string;
  children: ReactNode;
}) {
  return (
    <div className="grid min-h-screen bg-background lg:grid-cols-[minmax(0,1.08fr)_minmax(0,1fr)]">
      {/* Desktop Deep Burgundy editorial panel */}
      <div className="hidden lg:block">
        <AuthArtwork />
      </div>

      {/* Focused authentication column */}
      <div className="flex flex-col bg-background">
        <header className="flex items-center justify-between px-6 py-5 lg:px-10">
          <div className="lg:hidden">
            <ObstrixLogo size="sm" />
          </div>
          <div className="ml-auto">
            <ThemeToggle />
          </div>
        </header>

        <main className="flex flex-1 items-center justify-center px-6 py-8 sm:px-10">
          <div className="w-full max-w-[390px] space-y-7">
            <div className="space-y-2">
              <h1 className="font-display text-[30px] font-semibold tracking-[-0.03em] leading-[1.15] text-foreground">
                {title}
              </h1>
              <p className="text-[14px] leading-relaxed text-muted-foreground">{subtitle}</p>
            </div>

            <div>{children}</div>
          </div>
        </main>

        <footer className="px-6 py-5 text-center text-xs text-muted-foreground lg:px-10">
          OBSTRIX · Server-side sessions &amp; SHA-256 integrity verification
        </footer>
      </div>
    </div>
  );
}
