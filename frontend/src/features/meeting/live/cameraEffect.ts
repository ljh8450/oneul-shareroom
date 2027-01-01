import type { SelfieSegmentation } from '@mediapipe/selfie_segmentation';

type Model = typeof SelfieSegmentation;
const dir = '/camera-v1/';
let pending: Promise<Model> | undefined;
function load() {
  return pending ??= new Promise<Model>((resolve, reject) => {
    const script = document.createElement('script');
    script.src = dir + 'selfie_segmentation.js';
    script.onload = () => resolve((window as Window & { SelfieSegmentation?: Model }).SelfieSegmentation!);
    script.onerror = reject;
    document.head.appendChild(script);
  }).catch(e => { pending = undefined; throw e; });
}

// Only the canvas track may enter the peer connection when an effect is selected.
export async function disguise(raw: MediaStream, effect: File | 'blur', signal: AbortSignal) {
  const player = document.createElement('video');
  player.muted = player.playsInline = true;
  player.srcObject = raw;
  const canvas = document.createElement('canvas');
  const ctx = canvas.getContext('2d')!;
  let model: SelfieSegmentation | undefined, picture: ImageBitmap | undefined;
  let output: MediaStream | undefined, timer = 0, closed = false;
  const camera = raw.getVideoTracks()[0];
  function close() {
    if (closed) return;
    closed = true;
    signal.removeEventListener('abort', close);
    window.clearTimeout(timer);
    camera.stop();
    output?.getTracks().forEach(t => t.stop());
    player.srcObject = null;
    picture?.close();
    void model?.close().catch(() => {});
  }
  const end = () => {
    const track = output?.getVideoTracks()[0];
    close();
    track?.dispatchEvent(new Event('ended'));
  };
  camera.onended = end;
  signal.addEventListener('abort', close, { once:true });
  try {
    signal.throwIfAborted();
    await player.play();
    const w = player.videoWidth, h = player.videoHeight;
    const scale = Math.min(1, 640 / Math.max(w,h));
    canvas.width = Math.round(w*scale); canvas.height = Math.round(h*scale);
    if (effect !== 'blur') {
      if (effect.size > 8*1024*1024 || !['image/jpeg','image/png','image/webp'].includes(effect.type)) throw Error();
      picture = await createImageBitmap(effect, {resizeWidth:960});
      if (closed) { picture.close(); throw Error(); }
    } else if (!('filter' in ctx)) throw Error();
    const Segment = await load();
    if (closed) throw Error();
    model = new Segment({locateFile: name => dir + name});
    model.setOptions({modelSelection: w > h ? 1 : 0});
    let rendered = false;
    model.onResults(({image, segmentationMask}) => {
      if (closed) return;
      const {width:x,height:y} = canvas;
      ctx.save();
      ctx.clearRect(0,0,x,y);
      ctx.drawImage(segmentationMask,0,0,x,y);
      ctx.globalCompositeOperation = 'source-in';
      ctx.drawImage(image,0,0,x,y);
      ctx.globalCompositeOperation = 'destination-over';
      if (picture) {
        const ratio = Math.max(x/picture.width,y/picture.height);
        const a=picture.width*ratio,b=picture.height*ratio;
        ctx.drawImage(picture,(x-a)/2,(y-b)/2,a,b);
      } else {
        ctx.filter = 'blur(14px)';
        ctx.drawImage(image,-32,-32,x+64,y+64);
      }
      ctx.restore();
      rendered = true;
    });
    await model.send({image:player});
    if (!rendered || closed) throw Error();
    output = canvas.captureStream(15);
    const frame = async () => {
      if (closed) return;
      try { await model!.send({image:player}); }
      catch { end(); return; }
      if (!closed) timer = window.setTimeout(frame,65);
    };
    timer = window.setTimeout(frame,65);
    return {stream:output,close};
  } catch (error) { close(); throw error; }
}
