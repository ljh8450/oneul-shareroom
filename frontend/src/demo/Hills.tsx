/** A small panorama that fits the right edge of the planner at any width. */
export function Hills() {
  return <svg className="hills" viewBox="0 0 240 104" preserveAspectRatio="xMaxYMax meet" aria-hidden="true">
    <defs>
      <g id="pine">
        <path fill="#224c3f" d="M-1 0h2v-22h-2z" />
        <path fill="currentColor" d="M0-35l-7 15h3l-6 12q9 3 20 0L4-20h3z" />
        <path fill="#103f38" opacity=".2" d="M0-35v28l10-1-6-12h3z" />
      </g>
      <linearGradient id="field" x1="0" y1="1" x2=".8" y2="0">
        <stop stopColor="#a5d67c" /><stop offset="1" stopColor="#d5eb8d" />
      </linearGradient>
    </defs>
    <circle fill="#fff1bb" cx="165" cy="36" r="25" />
    <circle fill="#ffce65" cx="165" cy="36" r="19" />
    <path fill="white" opacity=".85" d="M55 31q0-5 8-5a10 10 0 0 1 19-1q9-2 10 6zM186 21q1-6 8-5a8 8 0 0 1 15 0q7 0 8 5z" />
    <path stroke="#477260" strokeWidth="1.5" fill="none" strokeLinecap="round" d="M103 28q4 0 6 4 1-4 5-4m5-9q3 0 5 3 1-3 4-3" />
    <path fill="#a1d6be" d="M38 94Q89 42 111 48t32 7Q190 25 240 38v66H38Z" />
    <path fill="#62ad8a" d="M38 102Q83 48 147 62t93-19v61H38Z" />
    <path fill="#368c70" d="M115 87q70-1 125-41v58H115Z" />
    <use href="#pine" transform="translate(185 73) scale(.74)" color="#347057" />
    <use href="#pine" transform="translate(194 74) scale(.96)" color="#367e63" />
    <path fill="url(#field)" d="M0 103Q77 92 104 77t62-10l74 29v8H0Z" />
    <g transform="translate(136 43)">
      <path fill="#fff6cf" d="M0 12 10 1l10 11v15H0z" />
      <path fill="#e4bd7f" d="M20 12h18v15H20z" />
      <path fill="#b95740" d="M-3 13 9-1h20l12 14H19L9 2 0 13Z" />
      <path fill="#eb8660" d="M10 0h19l11 12H20Z" />
      <path fill="#805338" d="M6 17h6v10H6zm20-2h7v6h-7zm0-21h4V3h-4z" />
      <circle fill="#aa683a" cx="9" cy="10" r="2" />
    </g>
    <path fill="#fff4bf" d="M143 70c-45 10 39 18-35 34h34c57-21-40-22 6-34z" />
    <path fill="#70b96e" d="M66 104q41-10 63 0Zm83 0q46-29 91-30v30Z" />
    <path fill="#358b61" d="M158 104q50-17 82-16v16Z" />
    <use href="#pine" transform="translate(105 84) scale(.8)" color="#287153" />
    <use href="#pine" transform="translate(116 84) scale(1.1)" color="#3d9361" />
    <use href="#pine" transform="translate(211 92) scale(1.14)" color="#24775c" />
    <use href="#pine" transform="translate(228 96) scale(1.65)" color="#165843" />
    <path stroke="#ffefa0" strokeWidth="3" strokeLinecap="round" d="M185 88h0m4-3h0m3 4h0m-107 7h0m6-2h0m-3 5h0" />
  </svg>;
}
