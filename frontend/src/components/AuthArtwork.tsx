import { ObstrixLogo } from "@/components/ObstrixLogo";

/**
 * Editorial Deep Burgundy panel for split-screen authentication pages.
 * Original dimensional SVG geometry representing layered, verified object storage.
 */
export function AuthArtwork() {
  return (
    <div className="relative flex h-full flex-col justify-between overflow-hidden bg-[#3B1D2A] p-10 text-[#F7F2F4] xl:p-14">
      {/* Subtle architectural tonal wash & fine dusty-rose grid */}
      <div
        aria-hidden="true"
        className="pointer-events-none absolute inset-0"
        style={{
          background:
            "radial-gradient(ellipse 80% 60% at 65% 35%, rgba(107, 43, 58, 0.55) 0%, rgba(59, 29, 42, 0) 70%)",
        }}
      />
      <svg
        aria-hidden="true"
        className="pointer-events-none absolute inset-0 h-full w-full opacity-[0.12]"
      >
        <defs>
          <pattern id="obstrix-burgundy-grid" width="44" height="44" patternUnits="userSpaceOnUse">
            <path d="M 44 0 L 0 0 0 44" fill="none" stroke="#C5A3AE" strokeWidth="0.6" />
          </pattern>
        </defs>
        <rect width="100%" height="100%" fill="url(#obstrix-burgundy-grid)" />
      </svg>

      {/* Top brand mark */}
      <div className="relative z-10 flex items-center justify-between">
        <ObstrixLogo variant="inverse" size="md" />
        <span className="text-[11px] font-mono uppercase tracking-[0.14em] text-[#C5A3AE]">
          Private Cloud Storage
        </span>
      </div>

      {/* Central dimensional layered storage composition */}
      <div className="relative z-10 my-auto flex flex-col items-start py-10">
        <svg
          xmlns="http://www.w3.org/2000/svg"
          viewBox="0 0 400 280"
          fill="none"
          aria-hidden="true"
          className="mb-10 w-full max-w-[380px] self-center"
        >
          {/* Ambient back ring */}
          <ellipse cx="200" cy="148" rx="164" ry="86" stroke="#C5A3AE" strokeOpacity="0.14" strokeWidth="1" />

          {/* Lower archive plane */}
          <path
            d="M46 196L200 256L354 196L200 136L46 196Z"
            fill="#2B141E"
            fillOpacity="0.7"
            stroke="#C5A3AE"
            strokeOpacity="0.32"
            strokeWidth="1.2"
          />
          {/* Middle versioned plane */}
          <path
            d="M66 150L200 202L334 150L200 98L66 150Z"
            fill="#6B2B3A"
            fillOpacity="0.45"
            stroke="#C5A3AE"
            strokeOpacity="0.52"
            strokeWidth="1.25"
          />
          {/* Active verified top plane */}
          <path
            d="M86 104L200 148L314 104L200 60L86 104Z"
            fill="#6B2B3A"
            fillOpacity="0.82"
            stroke="#C5A3AE"
            strokeWidth="1.5"
          />

          {/* Isometric corner guides */}
          <path d="M86 104V196" stroke="#C5A3AE" strokeOpacity="0.28" strokeWidth="1" strokeDasharray="3 5" />
          <path d="M314 104V196" stroke="#C5A3AE" strokeOpacity="0.28" strokeWidth="1" strokeDasharray="3 5" />
          <path d="M200 148V256" stroke="#F7F2F4" strokeOpacity="0.22" strokeWidth="1" />

          {/* Geometric OBSTRIX O emblem floating on top plane */}
          <path
            d="M200 78L226 93V117L200 132L174 117V93L200 78Z"
            stroke="#F7F2F4"
            strokeWidth="2.2"
            strokeLinejoin="round"
          />
          <rect x="190" y="96" width="20" height="5" rx="1.2" fill="#C5A3AE" />
          <rect x="190" y="105" width="20" height="5" rx="1.2" fill="#C5A3AE" />

          {/* Corner integrity vertices */}
          <circle cx="200" cy="60" r="2.5" fill="#F7F2F4" />
          <circle cx="86" cy="104" r="2" fill="#C5A3AE" />
          <circle cx="314" cy="104" r="2" fill="#C5A3AE" />
          <circle cx="200" cy="148" r="2.5" fill="#C5A3AE" />
        </svg>

        <div className="max-w-md space-y-3">
          <h2 className="font-display text-[32px] font-semibold leading-[1.15] tracking-[-0.03em] text-[#F7F2F4]">
            Your files. Always within reach.
          </h2>
          <p className="text-[15px] leading-relaxed text-[#C5A3AE]">
            Store, organize and share your files from one private workspace.
          </p>
        </div>
      </div>

      {/* Restrained footer strip */}
      <div className="relative z-10 flex items-center justify-between border-t border-[#C5A3AE]/20 pt-5 text-[11px] font-mono tracking-wide text-[#C5A3AE]">
        <span>SHA-256 Verified</span>
        <span>Resumable Uploads</span>
        <span>Private by Default</span>
      </div>
    </div>
  );
}
