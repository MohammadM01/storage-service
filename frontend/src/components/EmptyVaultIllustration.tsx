/**
 * Lightweight original layered-storage SVG illustrations for empty OBSTRIX states.
 * Built strictly with OBSTRIX semantic tokens (#364F6B, #3FC1C9, #FC5185, #F5F5F5).
 */
export type EmptyIllustrationVariant =
  | "files"
  | "folder"
  | "search"
  | "starred"
  | "recent"
  | "trash"
  | "shares"
  | "notifications"
  | "activity"
  | "admin";

export function EmptyVaultIllustration({
  className = "h-28 w-44",
  variant = "files",
}: {
  className?: string;
  variant?: EmptyIllustrationVariant;
}) {
  return (
    <svg
      xmlns="http://www.w3.org/2000/svg"
      viewBox="0 0 220 132"
      fill="none"
      aria-hidden="true"
      className={className}
    >
      {/* Subtle architectural base ellipse */}
      <ellipse
        cx="110"
        cy="108"
        rx="74"
        ry="12"
        className="fill-muted"
      />

      {variant === "folder" || variant === "files" ? (
        <g>
          {/* Rear stacked card */}
          <rect
            x="66"
            y="24"
            width="84"
            height="62"
            rx="10"
            className="fill-muted stroke-border"
            strokeWidth="1.25"
            transform="rotate(-5 108 55)"
          />
          {/* Main folder silhouette */}
          <path
            d="M54 44C54 39.582 57.582 36 62 36H89L98 46H158C162.418 46 166 49.582 166 54V92C166 96.418 162.418 100 158 100H62C57.582 100 54 96.418 54 92V44Z"
            className="fill-card stroke-border-strong"
            strokeWidth="1.4"
          />
          {/* Folder top edge highlight */}
          <path
            d="M55 58H165"
            className="stroke-border"
            strokeWidth="1.2"
          />
          {/* Mini OBSTRIX modular mark inside folder */}
          <rect x="96" y="70" width="16" height="16" rx="4" className="fill-primary/15 stroke-primary" strokeWidth="1.5" />
          <rect x="115" y="70" width="9" height="9" rx="2.5" className="fill-brand-turquoise" />
          {/* Upload accent node */}
          {variant === "files" && (
            <g>
              <circle cx="152" cy="40" r="14" className="fill-brand-turquoise/18 stroke-brand-turquoise" strokeWidth="1.25" />
              <path
                d="M152 45V35M152 35L148 39M152 35L156 39"
                className="stroke-brand-turquoise-deep"
                strokeWidth="1.75"
                strokeLinecap="round"
                strokeLinejoin="round"
              />
            </g>
          )}
        </g>
      ) : variant === "search" ? (
        <g>
          <rect x="64" y="28" width="76" height="58" rx="9" className="fill-card stroke-border-strong" strokeWidth="1.35" />
          <path d="M78 46H118M78 57H106M78 68H98" className="stroke-border-strong" strokeWidth="2.5" strokeLinecap="round" />
          <circle cx="128" cy="68" r="21" className="fill-background stroke-primary" strokeWidth="2.2" />
          <circle cx="128" cy="68" r="14" className="fill-brand-turquoise/12" />
          <path d="M144 84L159 99" className="stroke-primary" strokeWidth="3.5" strokeLinecap="round" />
          <circle cx="123" cy="63" r="3" className="fill-brand-turquoise" />
        </g>
      ) : variant === "starred" ? (
        <g>
          <rect x="60" y="34" width="100" height="62" rx="10" className="fill-card stroke-border-strong" strokeWidth="1.35" />
          <path d="M76 52H112M76 63H100" className="stroke-border" strokeWidth="2.5" strokeLinecap="round" />
          <circle cx="144" cy="40" r="18" className="fill-accent stroke-brand-turquoise/60" strokeWidth="1.25" />
          <path
            d="M144 29L147.2 35.6L154.5 36.6L149.2 41.7L150.5 49L144 45.5L137.5 49L138.8 41.7L133.5 36.6L140.8 35.6L144 29Z"
            className="fill-brand-turquoise/25 stroke-brand-turquoise-deep"
            strokeWidth="1.6"
            strokeLinejoin="round"
          />
          <rect x="76" y="76" width="28" height="6" rx="3" className="fill-primary/20" />
        </g>
      ) : variant === "recent" ? (
        <g>
          <circle cx="110" cy="60" r="34" className="fill-card stroke-border-strong" strokeWidth="1.4" />
          <circle cx="110" cy="60" r="26" className="fill-muted/70 stroke-border" strokeWidth="1" strokeDasharray="3 4" />
          <path d="M110 42V60L123 68" className="stroke-primary" strokeWidth="2.6" strokeLinecap="round" strokeLinejoin="round" />
          <circle cx="110" cy="60" r="3.5" className="fill-brand-turquoise" />
          <rect x="142" y="28" width="24" height="18" rx="4" className="fill-card stroke-brand-turquoise" strokeWidth="1.3" />
          <path d="M148 37H160" className="stroke-brand-turquoise-deep" strokeWidth="1.75" strokeLinecap="round" />
        </g>
      ) : variant === "trash" ? (
        <g>
          <path
            d="M84 42H136L131 95C130.5 98.4 127.6 101 124.2 101H95.8C92.4 101 89.5 98.4 89 95L84 42Z"
            className="fill-card stroke-border-strong"
            strokeWidth="1.4"
          />
          <path d="M77 36H143" className="stroke-primary" strokeWidth="2.4" strokeLinecap="round" />
          <path d="M98 36V30C98 28.343 99.343 27 101 27H119C120.657 27 122 28.343 122 30V36" className="stroke-primary" strokeWidth="1.8" />
          <path d="M101 55V85M110 55V85M119 55V85" className="stroke-border-strong" strokeWidth="1.75" strokeLinecap="round" />
          <circle cx="144" cy="48" r="7" className="fill-brand-turquoise/20" />
          <path d="M141 48L143.2 50.2L147.5 45.8" className="stroke-brand-turquoise-deep" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" />
        </g>
      ) : variant === "shares" ? (
        <g>
          <rect x="52" y="42" width="58" height="36" rx="18" className="fill-card stroke-primary" strokeWidth="2" />
          <rect x="110" y="42" width="58" height="36" rx="18" className="fill-accent stroke-brand-turquoise" strokeWidth="2" />
          <path d="M88 60H132" className="stroke-primary" strokeWidth="3" strokeLinecap="round" />
          <circle cx="152" cy="34" r="5" className="fill-brand-coral/80" />
        </g>
      ) : variant === "notifications" ? (
        <g>
          <path
            d="M110 26C96 26 86 37 86 50V72L78 82H142L134 72V50C134 37 124 26 110 26Z"
            className="fill-card stroke-border-strong"
            strokeWidth="1.5"
            strokeLinejoin="round"
          />
          <path d="M102 88C103.5 92.5 106.5 95 110 95C113.5 95 116.5 92.5 118 88" className="stroke-primary" strokeWidth="2" strokeLinecap="round" />
          <circle cx="132" cy="34" r="8" className="fill-brand-turquoise/20 stroke-brand-turquoise" strokeWidth="1.4" />
          <path d="M128.5 34L131 36.5L135.5 31.8" className="stroke-brand-turquoise-deep" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" />
        </g>
      ) : (
        <g>
          <path
            d="M52 84L88 62L116 74L146 44L170 54"
            className="stroke-brand-turquoise"
            strokeWidth="2.4"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
          <path
            d="M52 84L88 62L116 74L146 44L170 54V96H52V84Z"
            className="fill-brand-turquoise/12"
          />
          <circle cx="88" cy="62" r="4" className="fill-card stroke-primary" strokeWidth="2" />
          <circle cx="116" cy="74" r="4" className="fill-card stroke-primary" strokeWidth="2" />
          <circle cx="146" cy="44" r="5" className="fill-brand-turquoise stroke-card" strokeWidth="2" />
          <path d="M48 96H174" className="stroke-border-strong" strokeWidth="1.4" strokeLinecap="round" />
        </g>
      )}
    </svg>
  );
}
