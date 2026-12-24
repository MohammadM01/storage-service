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
      {/* Desktop hero panel */}
      <div className="hidden lg:block">
        <AuthArtwork />
      </div>

      {/* Focused authentication column */}
      <div className="flex flex-col bg-background">
        {/* Mobile branded header band (Deep Blue light / Zinc #111113 dark) */}
        <div className="bg-[#1D3147] dark:bg-[#111113] border-b border-transparent dark:border-[#2C2C30] px-5 py-4 text-[#FAFAFA] lg:hidden">
          <div className="flex items-center justify-between">
            <ObstrixLogo variant="inverse" size="sm" />
            <ThemeToggle variant="sidebar" />
          </div>
          <p className="mt-2.5 text-[12.5px] text-[#D4D4D8]/85">
            Your files. Beautifully organised.
          </p>
        </div>

        {/* Desktop top utility row */}
        <header className="hidden items-center justify-end px-10 py-5 lg:flex">
          <ThemeToggle />
        </header>

        <main className="flex flex-1 items-center justify-center px-5 py-8 sm:px-10 obstrix-page-enter">
          <div className="w-full max-w-[404px] space-y-6 rounded-2xl border border-border bg-card p-6 shadow-card sm:p-8 lg:border-0 lg:bg-transparent lg:p-0 lg:shadow-none">
            <div className="space-y-2">
              <h1 className="font-display text-[28px] sm:text-[30px] font-semibold tracking-[-0.03em] leading-[1.15] text-foreground">
                {title}
              </h1>
              <p className="text-[14px] leading-relaxed text-muted-foreground">{subtitle}</p>
            </div>

            <div>{children}</div>
          </div>
        </main>

        <footer className="px-6 py-5 text-center text-[11.5px] text-muted-foreground lg:px-10">
          OBSTRIX · Server-side sessions, TOTP 2FA &amp; SHA-256 integrity
        </footer>
      </div>
    </div>
  );
}
