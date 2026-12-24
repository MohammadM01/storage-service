import { ObstrixLogo } from "@/components/ObstrixLogo";

/**
 * Editorial authentication artwork panel.
 * Light mode: calm architectural Deep Blue (#1B3048).
 * Dark mode: neutral Zinc (#111113) with restrained Turquoise (#3FC1C9) accents.
 */
export function AuthArtwork() {
  return (
    <div className="relative flex h-full flex-col justify-between overflow-hidden bg-[#1D3147] dark:bg-[#111113] p-10 text-[#FAFAFA] xl:p-14 border-r border-transparent dark:border-[#2C2C30]">
      {/* Subtle tonal depth wash */}
      <div
        aria-hidden="true"
        className="pointer-events-none absolute inset-0 opacity-90 dark:opacity-55"
        style={{
          background:
            "radial-gradient(ellipse 75% 58% at 60% 38%, rgba(63, 193, 201, 0.14) 0%, rgba(17, 17, 19, 0) 70%)",
        }}
      />
      {/* Precision architectural grid */}
      <svg
        aria-hidden="true"
        className="pointer-events-none absolute inset-0 h-full w-full opacity-[0.06]"
      >
        <defs>
          <pattern id="obstrix-auth-grid" width="40" height="40" patternUnits="userSpaceOnUse">
            <path d="M 40 0 L 0 0 0 40" fill="none" stroke="#D4D4D8" strokeWidth="0.65" />
          </pattern>
        </defs>
        <rect width="100%" height="100%" fill="url(#obstrix-auth-grid)" />
      </svg>

      {/* Top brand bar */}
      <div className="relative z-10 flex items-center justify-between">
        <ObstrixLogo variant="inverse" size="md" />
        <span className="inline-flex items-center gap-1.5 rounded-full border border-white/12 bg-white/[0.05] px-3 py-1 font-mono text-[10.5px] uppercase tracking-[0.12em] text-[#D4D4D8]">
          <span className="h-1.5 w-1.5 rounded-full bg-[#3FC1C9] obstrix-pulse-soft" />
          Private Cloud
        </span>
      </div>

      {/* Central dimensional layered-storage composition */}
      <div className="relative z-10 my-auto flex flex-col items-start py-10">
        <svg
          xmlns="http://www.w3.org/2000/svg"
          viewBox="0 0 420 296"
          fill="none"
          aria-hidden="true"
          className="mb-10 w-full max-w-[400px] self-center"
        >
          {/* Ambient orbital guide */}
          <ellipse
            cx="210"
            cy="158"
            rx="172"
            ry="88"
            stroke="#A1A1AA"
            strokeOpacity="0.16"
            strokeWidth="1"
          />

          {/* Lower archival layer */}
          <path
            d="M48 206L210 266L372 206L210 146L48 206Z"
            className="fill-[#132232] dark:fill-[#18181B]"
            fillOpacity="0.9"
            stroke="#71717A"
            strokeOpacity="0.34"
            strokeWidth="1.2"
          />

          {/* Middle versioned layer */}
          <g className="obstrix-float-reverse">
            <path
              d="M70 156L210 208L350 156L210 104L70 156Z"
              className="fill-[#364F6B]/60 dark:fill-[#27272A]/85"
              stroke="#A1A1AA"
              strokeOpacity="0.36"
              strokeWidth="1.25"
            />
            <path
              d="M150 154L210 176L270 154"
              stroke="#FAFAFA"
              strokeOpacity="0.2"
              strokeWidth="1.3"
              strokeLinecap="round"
            />
          </g>

          {/* Subtle vertical structural guides */}
          <path d="M92 104V202" stroke="#A1A1AA" strokeOpacity="0.22" strokeWidth="1" strokeDasharray="3 5" />
          <path d="M328 104V202" stroke="#A1A1AA" strokeOpacity="0.22" strokeWidth="1" strokeDasharray="3 5" />
          <path d="M210 148V266" stroke="#3FC1C9" strokeOpacity="0.26" strokeWidth="1" />

          {/* Upper active layer with interlocking OBSTRIX mark */}
          <g className="obstrix-float-slow">
            <path
              d="M92 104L210 148L328 104L210 60L92 104Z"
              className="fill-[#253B52] dark:fill-[#202023]"
              fillOpacity="0.95"
              stroke="#3FC1C9"
              strokeWidth="1.5"
            />
            <g transform="translate(186 80)">
              <path
                d="M6 15C6 9.5 9.5 6 15 6H24V14H16C14.9 14 14 14.9 14 16V32C14 33.1 14.9 34 16 34H32C33.1 34 34 33.1 34 32V25H42V33C42 38.5 38.5 42 33 42H15C9.5 42 6 38.5 6 33V15Z"
                fill="#FAFAFA"
              />
              <rect x="28" y="6" width="14" height="14.5" rx="3.4" fill="#3FC1C9" />
            </g>

            <circle cx="210" cy="60" r="3" fill="#FAFAFA" />
            <circle cx="92" cy="104" r="2.5" fill="#3FC1C9" />
            <circle cx="328" cy="104" r="2.5" fill="#3FC1C9" />
            <circle cx="210" cy="148" r="3" fill="#3FC1C9" />
          </g>

          {/* Floating integrity indicator chips */}
          <g className="obstrix-float-reverse">
            <rect
              x="298"
              y="62"
              width="74"
              height="26"
              rx="13"
              className="fill-[#1D3147] dark:fill-[#27272A]"
              stroke="#52525B"
              strokeWidth="1"
            />
            <circle cx="313" cy="75" r="3.5" fill="#3FC1C9" />
            <rect x="323" y="72.5" width="36" height="5" rx="2.5" fill="#D4D4D8" fillOpacity="0.65" />
          </g>

          <g className="obstrix-float-slow">
            <rect
              x="44"
              y="124"
              width="66"
              height="24"
              rx="12"
              className="fill-[#1D3147] dark:fill-[#27272A]"
              stroke="#52525B"
              strokeWidth="1"
            />
            <circle cx="58" cy="136" r="3" fill="#FC5185" />
            <rect x="67" y="133.5" width="30" height="5" rx="2.5" fill="#D4D4D8" fillOpacity="0.6" />
          </g>
        </svg>

        <div className="max-w-md space-y-3">
          <h2 className="font-display text-[34px] font-semibold leading-[1.12] tracking-[-0.03em] text-[#FAFAFA]">
            Your files. Beautifully organised.
          </h2>
          <p className="text-[15px] leading-relaxed text-[#D4D4D8]/85">
            Private cloud storage with resumable uploads, verified integrity, version history and granular sharing.
          </p>
        </div>
      </div>

      {/* Restrained footer strip */}
      <div className="relative z-10 flex flex-wrap items-center justify-between gap-3 border-t border-white/10 pt-5 font-mono text-[11px] tracking-wide text-[#A1A1AA]">
        <span>SHA-256 Verified</span>
        <span>Malware Scanned</span>
        <span>Private by Default</span>
      </div>
    </div>
  );
}
