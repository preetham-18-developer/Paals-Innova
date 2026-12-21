/**
 * Off-main-thread Web Worker running pinned COCO-SSD (lite_mobilenet_v2)
 * on 300x300 downscaled ImageBitmap frames so UI & TTS stay silky at 60 FPS.
 */
import * as tf from '@tensorflow/tfjs';
import * as cocoSsd from '@tensorflow-models/coco-ssd';

type WorkerRequest =
  | { type: 'init' }
  | { type: 'detect'; id: number; bitmap: ImageBitmap; width: number; height: number };

let model: cocoSsd.ObjectDetection | null = null;
let canvas: OffscreenCanvas | null = null;
let ctx: OffscreenCanvasRenderingContext2D | null = null;

self.onmessage = async (event: MessageEvent<WorkerRequest>) => {
  const msg = event.data;
  if (msg.type === 'init') {
    try {
      await tf.ready();
      model = await cocoSsd.load({ base: 'lite_mobilenet_v2' });
      self.postMessage({ type: 'ready' });
    } catch (err) {
      self.postMessage({ type: 'error', message: err instanceof Error ? err.message : 'Model load failed' });
    }
    return;
  }

  if (msg.type === 'detect') {
    try {
      if (!model) {
        msg.bitmap.close();
        self.postMessage({ type: 'result', id: msg.id, detections: [], latencyMs: 0 });
        return;
      }
      const start = performance.now();
      if (!canvas) {
        canvas = new OffscreenCanvas(300, 300);
        ctx = canvas.getContext('2d');
      }
      ctx?.drawImage(msg.bitmap, 0, 0, 300, 300);
      msg.bitmap.close();

      const raw = await model.detect(canvas as unknown as HTMLCanvasElement);
      const sx = msg.width / 300;
      const sy = msg.height / 300;
      const detections = raw.map((d) => ({
        class: d.class,
        score: d.score,
        bbox: [d.bbox[0] * sx, d.bbox[1] * sy, d.bbox[2] * sx, d.bbox[3] * sy] as [number, number, number, number],
      }));
      const latencyMs = Math.round(performance.now() - start);
      self.postMessage({ type: 'result', id: msg.id, detections, latencyMs });
    } catch (err) {
      try { msg.bitmap.close(); } catch { /* noop */ }
      self.postMessage({ type: 'error', message: err instanceof Error ? err.message : 'Detection error' });
    }
  }
};
