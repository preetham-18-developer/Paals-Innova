import type { RawDetection } from './IoUTracker';

export interface DetectionResult {
  detections: RawDetection[];
  latencyMs: number;
}

export class TfDetectorClient {
  private worker: Worker | null = null;
  private ready = false;
  private inFlight = false;
  private nextId = 1;
  private onResult: ((res: DetectionResult) => void) | null = null;
  private onStatus: ((status: 'loading' | 'ready' | 'error', msg?: string) => void) | null = null;

  init(
    onResult: (res: DetectionResult) => void,
    onStatus?: (status: 'loading' | 'ready' | 'error', msg?: string) => void,
  ): void {
    this.onResult = onResult;
    this.onStatus = onStatus ?? null;
    this.onStatus?.('loading');
    this.worker = new Worker(new URL('./tf-worker.ts', import.meta.url), { type: 'module' });
    this.worker.onmessage = (ev: MessageEvent) => {
      const data = ev.data;
      if (data.type === 'ready') {
        this.ready = true;
        this.onStatus?.('ready');
      } else if (data.type === 'result') {
        this.inFlight = false;
        this.onResult?.({ detections: data.detections, latencyMs: data.latencyMs });
      } else if (data.type === 'error') {
        this.inFlight = false;
        this.onStatus?.('error', data.message);
      }
    };
    this.worker.postMessage({ type: 'init' });
  }

  submit(bitmap: ImageBitmap, width: number, height: number): boolean {
    if (!this.worker || !this.ready || this.inFlight) {
      bitmap.close();
      return false;
    }
    this.inFlight = true;
    this.worker.postMessage({ type: 'detect', id: this.nextId++, bitmap, width, height }, [bitmap]);
    return true;
  }

  dispose(): void {
    this.worker?.terminate();
    this.worker = null;
    this.ready = false;
    this.inFlight = false;
  }
}
