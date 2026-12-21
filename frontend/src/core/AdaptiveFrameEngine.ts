/**
 * Adaptive Motion-Gated Camera Engine:
 * - Zero-copy OffscreenCanvas ring buffer (drop-oldest backpressure)
 * - 64x36 grayscale motion gate:
 *     idle    -> 0.5-1 FPS
 *     walking -> 3-5 FPS
 *     burst   -> 8-10 FPS (sudden scene change)
 * - navigator.getBattery() thermal/power throttling
 */
export type MotionTier = 'idle' | 'walking' | 'burst';

export interface FramePacket {
  bitmap: ImageBitmap;
  timestamp: number;
  motionScore: number;
  luminance: number;
  tier: MotionTier;
}

interface BatteryLike {
  level: number;
  charging: boolean;
}

const MOTION_W = 64;
const MOTION_H = 36;
const RING_CAPACITY = 2;

export class AdaptiveFrameEngine {
  private readonly video: HTMLVideoElement;
  private readonly onFrame: (packet: FramePacket) => void;
  private readonly targetWidth: number;
  private readonly targetHeight: number;

  private motionCanvas: OffscreenCanvas | HTMLCanvasElement;
  private motionCtx: CanvasRenderingContext2D | OffscreenCanvasRenderingContext2D | null;
  private captureCanvas: OffscreenCanvas | HTMLCanvasElement;
  private captureCtx: CanvasRenderingContext2D | OffscreenCanvasRenderingContext2D | null;

  private prevGray: Uint8Array | null = null;
  private ring: FramePacket[] = [];
  private rafId: number | null = null;
  private running = false;
  private lastDispatchAt = 0;
  private lastLumaSampleAt = 0;
  private lastLuminance = 128;
  private lastTier: MotionTier = 'idle';
  private battery: BatteryLike | null = null;

  constructor(
    video: HTMLVideoElement,
    onFrame: (packet: FramePacket) => void,
    options?: { targetWidth?: number; targetHeight?: number },
  ) {
    this.video = video;
    this.onFrame = onFrame;
    this.targetWidth = options?.targetWidth ?? 300;
    this.targetHeight = options?.targetHeight ?? 300;

    this.motionCanvas = this.createCanvas(MOTION_W, MOTION_H);
    this.motionCtx = this.motionCanvas.getContext('2d', { willReadFrequently: true }) as
      | CanvasRenderingContext2D
      | OffscreenCanvasRenderingContext2D
      | null;

    this.captureCanvas = this.createCanvas(this.targetWidth, this.targetHeight);
    this.captureCtx = this.captureCanvas.getContext('2d') as
      | CanvasRenderingContext2D
      | OffscreenCanvasRenderingContext2D
      | null;

    this.initBatteryMonitor();
  }

  start(): void {
    if (this.running) return;
    this.running = true;
    this.tick();
  }

  stop(): void {
    this.running = false;
    if (this.rafId !== null) {
      cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
    while (this.ring.length > 0) {
      this.ring.shift()?.bitmap.close();
    }
  }

  get currentLuminance(): number {
    return this.lastLuminance;
  }

  get currentTier(): MotionTier {
    return this.lastTier;
  }

  private createCanvas(width: number, height: number): OffscreenCanvas | HTMLCanvasElement {
    if (typeof OffscreenCanvas !== 'undefined') {
      return new OffscreenCanvas(width, height);
    }
    const el = document.createElement('canvas');
    el.width = width;
    el.height = height;
    return el;
  }

  private initBatteryMonitor(): void {
    const nav = navigator as Navigator & { getBattery?: () => Promise<BatteryLike> };
    if (typeof nav.getBattery === 'function') {
      void nav.getBattery().then((bat) => {
        this.battery = bat;
      }).catch(() => {});
    }
  }

  private targetIntervalMs(tier: MotionTier): number {
    const lowPower = this.battery !== null && !this.battery.charging && this.battery.level < 0.25;
    if (tier === 'burst') return lowPower ? 200 : 110;   // ~9 FPS normal, ~5 FPS low battery
    if (tier === 'walking') return lowPower ? 400 : 220; // ~4.5 FPS normal, ~2.5 FPS low battery
    return lowPower ? 2000 : 1100;                       // ~0.9 FPS normal, ~0.5 FPS low battery
  }

  private tick = (): void => {
    if (!this.running) return;
    this.rafId = requestAnimationFrame(this.tick);

    if (this.video.readyState < 2 || !this.video.videoWidth || !this.motionCtx || !this.captureCtx) {
      return;
    }

    const now = performance.now();
    // Sample 64x36 grayscale frame at most every 100ms (zero full-res getImageData!)
    if (now - this.lastLumaSampleAt < 100) {
      return;
    }
    this.lastLumaSampleAt = now;

    this.motionCtx.drawImage(this.video, 0, 0, MOTION_W, MOTION_H);
    const imgData = this.motionCtx.getImageData(0, 0, MOTION_W, MOTION_H).data;
    const pixelCount = MOTION_W * MOTION_H;
    const gray = new Uint8Array(pixelCount);

    let lumaSum = 0;
    let diffSum = 0;
    for (let i = 0, p = 0; i < imgData.length; i += 4, p += 1) {
      const y = (0.299 * imgData[i] + 0.587 * imgData[i + 1] + 0.114 * imgData[i + 2]) | 0;
      gray[p] = y;
      lumaSum += y;
      if (this.prevGray) {
        diffSum += Math.abs(y - this.prevGray[p]);
      }
    }

    const luminance = lumaSum / pixelCount;
    const motionScore = this.prevGray ? diffSum / (pixelCount * 255) : 1.0;
    this.prevGray = gray;
    this.lastLuminance = Math.round(luminance * 10) / 10;

    const tier: MotionTier =
      motionScore >= 0.12 ? 'burst' : motionScore >= 0.03 ? 'walking' : 'idle';
    this.lastTier = tier;

    if (now - this.lastDispatchAt < this.targetIntervalMs(tier)) {
      return;
    }
    this.lastDispatchAt = now;

    this.captureCtx.drawImage(this.video, 0, 0, this.targetWidth, this.targetHeight);
    void createImageBitmap(this.captureCanvas).then((bitmap) => {
      if (!this.running) {
        bitmap.close();
        return;
      }
      // Drop-oldest ring buffer backpressure
      while (this.ring.length >= RING_CAPACITY) {
        this.ring.shift()?.bitmap.close();
      }
      const packet: FramePacket = {
        bitmap,
        timestamp: now,
        motionScore: Math.round(motionScore * 1000) / 1000,
        luminance: this.lastLuminance,
        tier,
      };
      this.ring.push(packet);
      const next = this.ring.shift();
      if (next) this.onFrame(next);
    }).catch(() => {});
  };
}
