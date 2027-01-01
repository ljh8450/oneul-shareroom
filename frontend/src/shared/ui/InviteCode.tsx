import { useEffect, useState, type ComponentProps } from 'react';

type Module = typeof import('qrcode.react');
let ready: Module | undefined;

// Load the encoder only for an open invite. The link and copy actions remain
// usable across a deploy or a failed download. Do not cache the invitation.
type Options = Pick<ComponentProps<Module['QRCodeSVG']>,
  'value' | 'size' | 'marginSize' | 'level' | 'title' | 'role' | 'aria-label' | 'style'>;
export function InviteCode({ canvas, ...props }: Options & { canvas?: boolean }) {
  const [module, set] = useState<Module | null | undefined>(ready);
  useEffect(() => {
    if (module !== undefined) return;
    let live = true;
    import('qrcode.react').then(value => {
      ready = value;
      if (live) set(value);
    }, () => { if (live) set(null); });
    return () => { live = false; };
  }, [module]);
  if (!module) return module === null
    ? <button type="button" className="team-secondary" onClick={() => set(undefined)}>QR 코드 다시 불러오기</button>
    : <span role="status">QR 코드 준비 중…</span>;
  const Code = canvas ? module.QRCodeCanvas : module.QRCodeSVG;
  return <Code {...props}/>;
}
