/** The accent color stylesheet (/theme.css), from the server's ACCENT_COLOR. The UI derives every accent shade from it. */

export function themeCss(accent: string): string {
  const r = parseInt(accent.slice(1, 3), 16);
  const g = parseInt(accent.slice(3, 5), 16);
  const b = parseInt(accent.slice(5, 7), 16);
  // WCAG relative luminance decides whether text on the accent is black or white
  const lin = (v: number) => {
    const s = v / 255;
    return s <= 0.03928 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
  };
  const lum = 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b);
  const on = lum > 0.4 ? '#111111' : '#ffffff';
  return `:root { --accent: ${accent}; --accent-rgb: ${r}, ${g}, ${b}; --on-accent: ${on}; }\n`;
}
