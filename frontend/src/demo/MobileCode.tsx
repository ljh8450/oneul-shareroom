import { useEffect, useState } from 'react';

// Only the desktop handoff needs the encoder. The standalone build inlines
// it. Linked tabs can still share the URL when the optional chunk is missing.
export function MobileCode({ url }: { url: string }) {
  const [Code, setCode] = useState<typeof import('qrcode.react').QRCodeSVG | null>();
  useEffect(() => {
    let current = true;
    async function load() {
      try {
        const module = await import('qrcode.react');
        if (current) setCode(() => module.QRCodeSVG);
      } catch {
        if (current) setCode(null);
      }
    }
    void load();
    return () => { current = false; };
  }, []);
  return Code ? <Code value={url} size={180} marginSize={3} title="모바일 체험 주소" />
    : Code === null ? <p role="alert">QR 코드를 불러오지 못했어요. 휴대폰에서 이 주소를 열어 주세요.<br /><a href={url}>{url}</a></p>
    : <p role="status">QR 코드 준비 중…</p>;
}
