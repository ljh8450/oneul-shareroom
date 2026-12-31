// Read before React mounts. The server renderer and dev server use the source URL.
const wordmark = typeof document !== 'undefined'
  ? document.querySelector<HTMLImageElement>('#root .brand-logo')?.getAttribute('src')
  : null;

export function BrandLogo() {
  return <img className="brand-logo" src={wordmark ?? '/icons/wordmark.svg'} alt="오늘, 공유함" width="139" height="32" />;
}
