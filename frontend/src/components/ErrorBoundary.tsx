import { Component, type ErrorInfo, type ReactNode } from "react";
import { ObstrixLogo } from "@/components/ObstrixLogo";
import { Button } from "@/components/ui/button";

interface State {
  hasError: boolean;
}

export class ErrorBoundary extends Component<{ children: ReactNode }, State> {
  state: State = { hasError: false };

  static getDerivedStateFromError(): State {
    return { hasError: true };
  }

  componentDidCatch(_error: Error, _info: ErrorInfo) {
    // Keep error boundary quiet without leaking internal details to console.
  }

  render() {
    if (this.state.hasError) {
      return (
        <div className="flex min-h-screen flex-col items-center justify-center bg-background p-6">
          <ObstrixLogo size="md" className="mb-6" />
          <div className="w-full max-w-md rounded-2xl border border-border bg-card p-8 text-center shadow-panel">
            <h1 className="font-display text-[19px] font-semibold tracking-[-0.015em] text-foreground">
              Something went wrong
            </h1>
            <p className="mt-2 text-[13.5px] leading-relaxed text-muted-foreground">
              An unexpected display error occurred. Reloading the page usually restores your workspace safely.
            </p>
            <Button className="mt-6" onClick={() => window.location.reload()}>
              Reload OBSTRIX
            </Button>
          </div>
        </div>
      );
    }
    return this.props.children;
  }
}
